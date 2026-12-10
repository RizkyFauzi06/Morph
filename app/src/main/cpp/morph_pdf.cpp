/*
 * Copyright (C) 2026 Rizki Fauzi
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

// PBI 6.6: thin JNI layer over PDFium's text API. It only hands characters (code point, box, size,
// bold/italic) to Kotlin; all layout heuristics live in core/PdfLayout.kt. PDFium is not thread-safe:
// Pdfium.kt's callers hold synchronized(Pdfium) for a whole document.
#include <jni.h>
#include <android/log.h>

#include <cmath>
#include <cstring>
#include <string>
#include <vector>

#include "fpdfview.h"
#include "fpdf_text.h"

namespace {

constexpr int FLAG_BOLD = 1;
constexpr int FLAG_ITALIC = 2;
constexpr int PDF_FONT_ITALIC = 1 << 6;
constexpr int PDF_FONT_FORCE_BOLD = 1 << 18;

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
    FPDF_PAGE page = FPDF_LoadPage(reinterpret_cast<FPDF_DOCUMENT>(doc), index);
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
    FPDF_ClosePage(page);
    jfloatArray arr = env->NewFloatArray(static_cast<jsize>(out.size()));
    if (arr) env->SetFloatArrayRegion(arr, 0, static_cast<jsize>(out.size()), out.data());
    return arr;
}

extern "C" JNIEXPORT void JNICALL
Java_com_morph_app_core_Pdfium_close(JNIEnv *, jclass, jlong doc) {
    if (doc != 0) FPDF_CloseDocument(reinterpret_cast<FPDF_DOCUMENT>(doc));
}
