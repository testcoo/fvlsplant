// 自动生成: 25 个 JNI 入口的 naked 跳板（arm64）
// 每个跳板: adrp+add 取 fv_orig 表地址 -> ldr 取对应槽位 -> br
    .text
.macro FV_TRAMP name, off
    .globl \name
    .type \name, %function
    .p2align 2
\name:
    adrp x16, fv_orig
    add  x16, x16, :lo12:fv_orig
    ldr  x16, [x16, #\off]
    br   x16
    .size \name, .-\name
.endm

    FV_TRAMP Java_com_fooview_android_keywords_KeywordList_attachUrlId, 0
    FV_TRAMP Java_com_fooview_android_keywords_KeywordList_closeKeywordsDB, 8
    FV_TRAMP Java_com_fooview_android_keywords_KeywordList_createKeywordsDB, 16
    FV_TRAMP Java_com_fooview_android_keywords_KeywordList_deleteUrlById, 24
    FV_TRAMP Java_com_fooview_android_keywords_KeywordList_getDbVersion, 32
    FV_TRAMP Java_com_fooview_android_keywords_KeywordList_getDefaultUrl, 40
    FV_TRAMP Java_com_fooview_android_keywords_KeywordList_getLibVersion, 48
    FV_TRAMP Java_com_fooview_android_keywords_KeywordList_getLikeNumber, 56
    FV_TRAMP Java_com_fooview_android_keywords_KeywordList_getMostUsedTag, 64
    FV_TRAMP Java_com_fooview_android_keywords_KeywordList_getRandomUrl, 72
    FV_TRAMP Java_com_fooview_android_keywords_KeywordList_getTags, 80
    FV_TRAMP Java_com_fooview_android_keywords_KeywordList_getUrlAllTitles, 88
    FV_TRAMP Java_com_fooview_android_keywords_KeywordList_getUrlTitle, 96
    FV_TRAMP Java_com_fooview_android_keywords_KeywordList_getUrls, 104
    FV_TRAMP Java_com_fooview_android_keywords_KeywordList_likeUrl, 112
    FV_TRAMP Java_com_fooview_android_keywords_KeywordList_openKeywordsDB, 120
    FV_TRAMP Java_com_fooview_android_keywords_KeywordList_openTagDB, 128
    FV_TRAMP Java_com_fooview_android_keywords_KeywordList_setDefaultUrl, 136
    FV_TRAMP Java_com_fooview_android_keywords_KeywordList_setUrlTitle, 144
    FV_TRAMP Java_com_fooview_android_keywords_KeywordList_tagUrl, 152
    FV_TRAMP Java_com_fooview_android_keywords_KeywordList_unsetDefaultUrl, 160
    FV_TRAMP Java_com_fooview_android_keywords_KeywordList_updateFrequnce, 168
    FV_TRAMP Java_com_fooview_android_keywords_KeywordList_updateKeywordsDB, 176
    FV_TRAMP Java_com_fooview_android_keywords_KeywordList_updateUrl, 184
    FV_TRAMP Java_com_fooview_android_keywords_KeywordList_urlHasBeenLiked, 192

    .section .note.GNU-stack,"",@progbits
