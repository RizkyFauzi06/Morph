/*
 * Copyright (C) 2026 Rizki Fauzi
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

// PBI 6.6 / 6.8: thin JNI layer over PDFium's text, page object and region-render APIs. All layout
// heuristics live in Kotlin (core/PdfPictures.kt, core/PdfLayout.kt). PDFium is not thread-safe:
// Pdfium.kt's callers hold synchronized(Pdfium) for a whole document.
#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

#include "fpdfview.h"
#include "fpdf_edit.h"
#include "fpdf_text.h"

namespace {

constexpr int FLAG_BOLD = 1;
constexpr int FLAG_ITALIC = 2;
constexpr int PDF_FONT_ITALIC = 1 << 6;
constexpr int PDF_FONT_FORCE_BOLD = 1 << 18;

constexpr int IMAGE_PNG = 1;
constexpr int IMAGE_COPY = 2;
constexpr int IMAGE_JPEG = 3;
constexpr int MAX_FORM_DEPTH = 5;
constexpr int MAX_OBJECTS = 20000;

// 1-page cache (callers hold synchronized(Pdfium)) so pageChars + pageObjects parse each page once.
FPDF_DOCUMENT cachedDoc = nullptr;
int cachedIndex = -1;
FPDF_PAGE cachedPage = nullptr;

FPDF_PAGE loadPageCached(jlong docHandle, jint index) {
    auto doc = reinterpret_cast<FPDF_DOCUMENT>(docHandle);
    if (!doc || index < 0) return nullptr;
    if (cachedDoc == doc && cachedIndex == index && cachedPage) return cachedPage;
    if (cachedPage) {
        FPDF_ClosePage(cachedPage);
        cachedPage = nullptr;
    }
    cachedDoc = doc;
    cachedIndex = index;
    cachedPage = FPDF_LoadPage(doc, index);
    if (!cachedPage) cachedIndex = -1;
    return cachedPage;
}

void clearPageCache(jlong docHandle) {
    auto doc = reinterpret_cast<FPDF_DOCUMENT>(docHandle);
    if (cachedDoc == doc) {
        if (cachedPage) FPDF_ClosePage(cachedPage);
        cachedPage = nullptr;
        cachedDoc = nullptr;
        cachedIndex = -1;
    }
}

bool contains(const std::string &s, const char *needle) { return s.find(needle) != std::string::npos; }

int styleFlags(FPDF_TEXTPAGE text, int i) {
    char name[128] = {0};
    int fontFlags = 0;
    unsigned long len = FPDFText_GetFontInfo(text, i, name, sizeof(name) - 1, &fontFlags);
    std::string n = len > 0 && len <= sizeof(name) ? name : "";
    int flags = 0;
    if (FPDFText_GetFontWeight(text, i) >= 600 || contains(n, "Bold") || contains(n, "Black") ||
        contains(n, "Heavy") || (fontFlags & PDF_FONT_FORCE_BOLD))
        flags |= FLAG_BOLD;
    if ((fontFlags & PDF_FONT_ITALIC) || contains(n, "Italic") || contains(n, "Oblique")) flags |= FLAG_ITALIC;
    return flags;
}

// Tf size times the text matrix scale: "/F1 1 Tf" + "12 0 0 12 x y Tm" (Ghostscript and others) is 12 pt
double effectiveSize(FPDF_TEXTPAGE text, int i) {
    double size = FPDFText_GetFontSize(text, i);
    FS_MATRIX m;
    if (FPDFText_GetMatrix(text, i, &m)) {
        double scale = std::hypot(m.c, m.d);
        if (scale > 0) return size * scale;
    }
    return size;
}

FS_MATRIX identityMatrix() { return FS_MATRIX{1.f, 0.f, 0.f, 1.f, 0.f, 0.f}; }

FS_MATRIX mulMatrix(const FS_MATRIX &P, const FS_MATRIX &F) {
    return FS_MATRIX{
        P.a * F.a + P.c * F.b,
        P.b * F.a + P.d * F.b,
        P.a * F.c + P.c * F.d,
        P.b * F.c + P.d * F.d,
        P.a * F.e + P.c * F.f + P.e,
        P.b * F.e + P.d * F.f + P.f
    };
}

void transformBounds(const FS_MATRIX &m, float l, float b, float r, float t,
                     float &minX, float &minY, float &maxX, float &maxY) {
    const float xs[4] = {l, r, l, r};
    const float ys[4] = {b, b, t, t};
    minX = minY = 1e30f;
    maxX = maxY = -1e30f;
    for (int i = 0; i < 4; i++) {
        float x = m.a * xs[i] + m.c * ys[i] + m.e;
        float y = m.b * xs[i] + m.d * ys[i] + m.f;
        minX = std::min(minX, x);
        maxX = std::max(maxX, x);
        minY = std::min(minY, y);
        maxY = std::max(maxY, y);
    }
}

template <typename Visitor>
bool walkImages(FPDF_PAGE page, FPDF_PAGEOBJECT formObj, const FS_MATRIX &formMatrix,
                int depth, int &records, int &imageIndex, Visitor &&visitor) {
    int count = formObj ? FPDFFormObj_CountObjects(formObj) : FPDFPage_CountObjects(page);
    for (int i = 0; i < count && records < MAX_OBJECTS; i++) {
        FPDF_PAGEOBJECT obj = formObj
            ? FPDFFormObj_GetObject(formObj, static_cast<unsigned long>(i))
            : FPDFPage_GetObject(page, i);
        if (!obj) continue;
        int type = FPDFPageObj_GetType(obj);
        if (type == FPDF_PAGEOBJ_FORM) {
            if (depth < MAX_FORM_DEPTH) {
                FS_MATRIX fm = identityMatrix();
                if (!FPDFPageObj_GetMatrix(obj, &fm)) fm = identityMatrix();
                if (!walkImages(page, obj, mulMatrix(formMatrix, fm), depth + 1, records, imageIndex, visitor)) {
                    return false;
                }
            }
        } else if (type == FPDF_PAGEOBJ_IMAGE) {
            float l = 0, b = 0, r = 0, t = 0;
            if (!FPDFPageObj_GetBounds(obj, &l, &b, &r, &t)) continue;
            records++;
            if (!visitor(obj, formMatrix, imageIndex++, l, b, r, t)) return false;
        }
    }
    return true;
}

bool hasMask(FPDF_DOCUMENT doc, FPDF_PAGE page, FPDF_PAGEOBJECT obj) {
    FPDF_BITMAP bmp = FPDFImageObj_GetRenderedBitmap(doc, page, obj);
    if (!bmp) return true;
    int fmt = FPDFBitmap_GetFormat(bmp);
    if (fmt != FPDFBitmap_BGRA && fmt != FPDFBitmap_BGRA_Premul) {
        FPDFBitmap_Destroy(bmp);
        return false;
    }
    int w = FPDFBitmap_GetWidth(bmp);
    int h = FPDFBitmap_GetHeight(bmp);
    int stride = FPDFBitmap_GetStride(bmp);
    const auto *buf = static_cast<const uint8_t *>(FPDFBitmap_GetBuffer(bmp));
    bool masked = false;
    if (buf && w > 0 && h > 0 && stride >= w * 4) {
        int x0 = w > 2 ? 1 : 0;
        int x1 = w > 2 ? w - 2 : w - 1;
        int y0 = h > 2 ? 1 : 0;
        int y1 = h > 2 ? h - 2 : h - 1;
        for (int y = y0; y <= y1 && !masked; y++) {
            const uint8_t *row = buf + static_cast<size_t>(y) * stride;
            for (int x = x0; x <= x1; x++) {
                if (row[x * 4 + 3] < 250) {
                    masked = true;
                    break;
                }
            }
        }
    }
    FPDFBitmap_Destroy(bmp);
    return masked;
}

uint64_t fnvHash(const uint8_t *data, size_t len) {
    uint64_t h = 14695981039346656037ULL;
    for (size_t i = 0; i < len; i++) {
        h ^= data[i];
        h *= 1099511628211ULL;
    }
    return h;
}

uint64_t imageHash53(FPDF_PAGEOBJECT obj, unsigned int pw, unsigned int ph) {
    unsigned long len = FPDFImageObj_GetImageDataRaw(obj, nullptr, 0);
    if (len > 0) {
        std::vector<uint8_t> buf(len);
        unsigned long got = FPDFImageObj_GetImageDataRaw(obj, buf.data(), len);
        return fnvHash(buf.data(), std::min(got, len)) & ((1ULL << 53) - 1ULL);
    }
    len = FPDFImageObj_GetImageDataDecoded(obj, nullptr, 0);
    if (len > 0) {
        std::vector<uint8_t> buf(len);
        unsigned long got = FPDFImageObj_GetImageDataDecoded(obj, buf.data(), len);
        return fnvHash(buf.data(), std::min(got, len)) & ((1ULL << 53) - 1ULL);
    }
    uint32_t dims[2] = {pw, ph};
    return fnvHash(reinterpret_cast<const uint8_t *>(dims), sizeof(dims)) & ((1ULL << 53) - 1ULL);
}

}  // namespace

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *, void *) {
    FPDF_InitLibrary();
    return JNI_VERSION_1_6;
}

// Handle (a pointer, possibly "negative" with arm64 heap tagging) or -FPDF_GetLastError() in -64..-1.
extern "C" JNIEXPORT jlong JNICALL
Java_com_morph_app_core_Pdfium_open(JNIEnv *env, jclass, jstring path) {
    const char *utf = env->GetStringUTFChars(path, nullptr);
    if (!utf) return -1;
    FPDF_DOCUMENT doc = FPDF_LoadDocument(utf, nullptr);
    env->ReleaseStringUTFChars(path, utf);
    if (!doc) {
        unsigned long err = FPDF_GetLastError();
        return err == 0 || err > 63 ? -1 : -static_cast<jlong>(err);
    }
    return reinterpret_cast<jlong>(doc);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_morph_app_core_Pdfium_pageCount(JNIEnv *, jclass, jlong doc) {
    return FPDF_GetPageCount(reinterpret_cast<FPDF_DOCUMENT>(doc));
}

// [width, height, then per char: code point, left, bottom, right, top, font size, flags]
extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_morph_app_core_Pdfium_pageChars(JNIEnv *env, jclass, jlong doc, jint index) {
    FPDF_PAGE page = loadPageCached(doc, index);
    if (!page) return nullptr;
    std::vector<jfloat> out;
    out.push_back(static_cast<jfloat>(FPDF_GetPageWidthF(page)));
    out.push_back(static_cast<jfloat>(FPDF_GetPageHeightF(page)));
    FPDF_TEXTPAGE text = FPDFText_LoadPage(page);
    if (text) {
        int n = FPDFText_CountChars(text);
        out.reserve(2 + 7 * static_cast<size_t>(n > 0 ? n : 0));
        for (int i = 0; i < n; i++) {
            double l = 0, r = 0, b = 0, t = 0;
            if (!FPDFText_GetCharBox(text, i, &l, &r, &b, &t)) continue;
            out.push_back(static_cast<jfloat>(FPDFText_GetUnicode(text, i)));
            out.push_back(static_cast<jfloat>(l));
            out.push_back(static_cast<jfloat>(b));
            out.push_back(static_cast<jfloat>(r));
            out.push_back(static_cast<jfloat>(t));
            out.push_back(static_cast<jfloat>(effectiveSize(text, i)));
            out.push_back(static_cast<jfloat>(styleFlags(text, i)));
        }
        FPDFText_ClosePage(text);
    }
    jfloatArray arr = env->NewFloatArray(static_cast<jsize>(out.size()));
    if (arr) env->SetFloatArrayRegion(arr, 0, static_cast<jsize>(out.size()), out.data());
    return arr;
}

// [left, bottom, right, top, rotation 0..3] of page, then 8 per object: kind, l, b, r, t, pxW, pxH, hash
extern "C" JNIEXPORT jdoubleArray JNICALL
Java_com_morph_app_core_Pdfium_pageObjects(JNIEnv *env, jclass, jlong docHandle, jint index) {
    FPDF_PAGE page = loadPageCached(docHandle, index);
    if (!page) return nullptr;
    auto doc = reinterpret_cast<FPDF_DOCUMENT>(docHandle);

    FS_RECTF box{};
    if (!FPDF_GetPageBoundingBox(page, &box)) {
        box.left = 0.f;
        box.bottom = 0.f;
        box.right = FPDF_GetPageWidthF(page);
        box.top = FPDF_GetPageHeightF(page);
    }
    int rot = FPDFPage_GetRotation(page);
    if (rot < 0 || rot > 3) rot = 0;

    std::vector<jdouble> out;
    out.push_back(box.left);
    out.push_back(box.bottom);
    out.push_back(box.right);
    out.push_back(box.top);
    out.push_back(static_cast<jdouble>(rot));

    int records = 0;
    int imageIndex = 0;
    walkImages(page, nullptr, identityMatrix(), 0, records, imageIndex,
        [&](FPDF_PAGEOBJECT obj, const FS_MATRIX &formMatrix, int, float l, float b, float r, float t) -> bool {
            float minX, minY, maxX, maxY;
            transformBounds(formMatrix, l, b, r, t, minX, minY, maxX, maxY);

            unsigned int pw = 0, ph = 0;
            FPDFImageObj_GetImagePixelSize(obj, &pw, &ph);

            int fc = FPDFImageObj_GetImageFilterCount(obj);
            bool hasDct = false;
            bool hasJpx = false;
            for (int k = 0; k < fc; k++) {
                char fbuf[64] = {0};
                FPDFImageObj_GetImageFilter(obj, k, fbuf, sizeof(fbuf) - 1);
                if (std::strcmp(fbuf, "DCTDecode") == 0) hasDct = true;
                else if (std::strcmp(fbuf, "JPXDecode") == 0) hasJpx = true;
            }
            bool singleDct = (fc == 1 && hasDct);

            FS_MATRIX im = identityMatrix();
            bool gotIm = FPDFPageObj_GetMatrix(obj, &im);
            FS_MATRIX total = mulMatrix(formMatrix, im);
            bool upright = gotIm && total.a > 0.f && total.d > 0.f &&
                std::fabs(total.b) <= 1e-3f * total.a &&
                std::fabs(total.c) <= 1e-3f * total.d;

            int kind = IMAGE_PNG;
            if (singleDct && rot == 0 && upright && !hasMask(doc, page, obj)) {
                kind = IMAGE_COPY;
            } else if (hasDct || hasJpx) {
                kind = IMAGE_JPEG;
            }

            uint64_t hash = imageHash53(obj, pw, ph);
            out.push_back(static_cast<jdouble>(kind));
            out.push_back(minX);
            out.push_back(minY);
            out.push_back(maxX);
            out.push_back(maxY);
            out.push_back(static_cast<jdouble>(pw));
            out.push_back(static_cast<jdouble>(ph));
            out.push_back(static_cast<jdouble>(hash));
            return true;
        });

    jdoubleArray arr = env->NewDoubleArray(static_cast<jsize>(out.size()));
    if (arr) env->SetDoubleArrayRegion(arr, 0, static_cast<jsize>(out.size()), out.data());
    return arr;
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_morph_app_core_Pdfium_jpegBytes(JNIEnv *env, jclass, jlong docHandle, jint index, jint targetImage) {
    if (targetImage < 0) return nullptr;
    FPDF_PAGE page = loadPageCached(docHandle, index);
    if (!page) return nullptr;

    jbyteArray result = nullptr;
    int records = 0;
    int imageIndex = 0;
    walkImages(page, nullptr, identityMatrix(), 0, records, imageIndex,
        [&](FPDF_PAGEOBJECT obj, const FS_MATRIX &, int imgIdx, float, float, float, float) -> bool {
            if (imgIdx != targetImage) return true;
            if (FPDFImageObj_GetImageFilterCount(obj) == 1) {
                char fbuf[64] = {0};
                FPDFImageObj_GetImageFilter(obj, 0, fbuf, sizeof(fbuf) - 1);
                if (std::strcmp(fbuf, "DCTDecode") == 0) {
                    unsigned long len = FPDFImageObj_GetImageDataRaw(obj, nullptr, 0);
                    if (len > 0) {
                        std::vector<uint8_t> buf(len);
                        unsigned long got = FPDFImageObj_GetImageDataRaw(obj, buf.data(), len);
                        if (got > 0) {
                            jsize jlen = static_cast<jsize>(std::min(got, len));
                            result = env->NewByteArray(jlen);
                            if (result) {
                                env->SetByteArrayRegion(result, 0, jlen, reinterpret_cast<const jbyte *>(buf.data()));
                            }
                        }
                    }
                }
            }
            return false;
        });
    return result;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_morph_app_core_Pdfium_renderRegion(JNIEnv *env, jclass, jlong docHandle, jint index,
                                            jfloat left, jfloat bottom, jfloat right, jfloat top,
                                            jobject bitmap) {
    FPDF_PAGE page = loadPageCached(docHandle, index);
    if (!page || !bitmap) return JNI_FALSE;

    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || info.width == 0 || info.height == 0) return JNI_FALSE;

    constexpr int PROBE = 100000;
    const double xs[4] = {left, right, left, right};
    const double ys[4] = {bottom, bottom, top, top};
    int minDx = 0, maxDx = 0, minDy = 0, maxDy = 0;
    for (int i = 0; i < 4; i++) {
        int dx = 0, dy = 0;
        if (!FPDF_PageToDevice(page, 0, 0, PROBE, PROBE, 0, xs[i], ys[i], &dx, &dy)) return JNI_FALSE;
        if (i == 0) {
            minDx = maxDx = dx;
            minDy = maxDy = dy;
        } else {
            minDx = std::min(minDx, dx);
            maxDx = std::max(maxDx, dx);
            minDy = std::min(minDy, dy);
            maxDy = std::max(maxDy, dy);
        }
    }

    double u0 = static_cast<double>(minDx) / PROBE;
    double u1 = static_cast<double>(maxDx) / PROBE;
    double v0 = static_cast<double>(minDy) / PROBE;
    double v1 = static_cast<double>(maxDy) / PROBE;
    double du = u1 - u0;
    double dv = v1 - v0;
    if (du <= 1e-5 || dv <= 1e-5 || info.width / du > 1e8 || info.height / dv > 1e8) return JNI_FALSE;

    int sizeX = static_cast<int>(std::lround(info.width / du));
    int sizeY = static_cast<int>(std::lround(info.height / dv));
    int startX = -static_cast<int>(std::lround(u0 * sizeX));
    int startY = -static_cast<int>(std::lround(v0 * sizeY));

    void *pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) return JNI_FALSE;
    int bw = static_cast<int>(info.width);
    int bh = static_cast<int>(info.height);
    FPDF_BITMAP fbmp = FPDFBitmap_CreateEx(bw, bh, FPDFBitmap_BGRA, pixels, static_cast<int>(info.stride));
    jboolean ok = JNI_FALSE;
    if (fbmp) {
        FPDFBitmap_FillRect(fbmp, 0, 0, bw, bh, 0xFFFFFFFF);
        FPDF_RenderPageBitmap(fbmp, page, startX, startY, sizeX, sizeY, 0, FPDF_ANNOT | FPDF_REVERSE_BYTE_ORDER);
        FPDFBitmap_Destroy(fbmp);
        ok = JNI_TRUE;
    }
    AndroidBitmap_unlockPixels(env, bitmap);
    return ok;
}

extern "C" JNIEXPORT void JNICALL
Java_com_morph_app_core_Pdfium_close(JNIEnv *, jclass, jlong doc) {
    clearPageCache(doc);
    if (doc != 0) FPDF_CloseDocument(reinterpret_cast<FPDF_DOCUMENT>(doc));
}
