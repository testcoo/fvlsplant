// FV 1.7.0 hook 脚本（L2 通用桥，Rhino 1.9.3 + ES6，runner build B4）。
// 由 files/fv_hooker.dex 里的 fv.Hooker 在 FV 启动时一次性读取、编译并调用 onLoad(api)；
// 改脚本后强停重开 FV 生效，不需要重跑 CI。
//
// 功能：
//   A. 原有“定时 bug 修复”（e0.b.d）。
//   B. 让 FV 内置浏览器支持打开 file:/// 本地 html 网页：
//      1) FVWebWidget.J1(String url, String postData) —— 浏览器加载 URL 的总入口。
//         原逻辑只认 http/https（q5.q1.v0 为 false 时一律拼成 "http://" + url），
//         file:///... 会被拼成 "http://file:///..." 打不开；这里拦截 file:// 直接 loadUrl。
//      2) FVWebWidget.v1(String url) —— shouldOverrideUrlLoading 里处理“非 http(s)/ftp 协议”的方法。
//         原逻辑对 file:// 返回 true 并尝试丢给外部应用打开（页面内 file:// 链接会被吞掉）；
//         这里改为启用文件访问后用当前 WebView 直接 loadUrl，并返回 true 表示已处理。
//      3) n4.e$b0.c(View) —— 浏览器地址栏“前往/回车”回调。
//         原逻辑用 q5.q1.v0 / q5.q1.w0 判断输入，file:// 都不匹配，会被当成搜索词去搜网页；
//         这里识别 file:// 输入后直接调用 FVWebWidget.I1(url) 加载。
//   S. 静态方法测试：q5.q1.v0(String)（返回 boolean，静态方法，无 this）。
//      对 file:// 返回 true，其余仍走 ctx.backup()，用于验证 B4 的静态 hook 支持。
//
// 说明：q5.q1 / FVWebWidget.J1 / FVWebWidget.v1 / n4.e$b0 均为 FV 1.7.0 的混淆名，
//       FV 升级后如变更需按新 APK 重新核对。
//
// 详细说明见 docs/JS_HOOK_API.md。
function _str(v) {
    return v == null ? "" : String(v);
}

// 是否 file:// URL（大小写不敏感）
function _isFileUrl(s) {
    if (s == null) return false;
    const t = String(s);
    if (t.length < 7) return false;
    return t.toLowerCase().indexOf("file://") === 0;
}

// 反射读 Java 实例字段（沿父类链查找；失败返回 null）
function _getField(obj, name) {
    if (obj == null) return null;
    let cls = obj.getClass();
    while (cls != null) {
        try {
            const f = cls.getDeclaredField(name);
            f.setAccessible(true);
            return f.get(obj);
        } catch (e) {
            cls = cls.getSuperclass();
        }
    }
    return null;
}

// 反射写 Java 实例字段（沿父类链查找；失败返回 false）
function _setField(obj, name, value) {
    if (obj == null) return false;
    let cls = obj.getClass();
    while (cls != null) {
        try {
            const f = cls.getDeclaredField(name);
            f.setAccessible(true);
            f.set(obj, value);
            return true;
        } catch (e) {
            cls = cls.getSuperclass();
        }
    }
    return false;
}

// 取 FVWebWidget 内部 WebView（getWebView() 返回 android.webkit.WebView）
function _getWebView(ctx, widget) {
    try {
        return ctx.call(widget, "getWebView");
    } catch (e) {
        ctx.log("getWebView failed: " + e);
        return null;
    }
}

// 让 WebView 允许 file:// 访问（1.7.0 targetSdk=29 默认允许，这里显式打开以防 ROM/后续版本收紧）
function _enableFileAccess(ctx, wv) {
    if (wv == null) return;
    try {
        const st = ctx.call(wv, "getSettings");
        if (st == null) return;
        ctx.call(st, "setAllowFileAccess", true);
        ctx.call(st, "setAllowFileAccessFromFileURLs", true);
    } catch (e) {
        ctx.log("enableFileAccess failed: " + e);
    }
}

function onLoad(api) {
    // A. 原有定时 bug 修复
    api.hook("e0.b", "d", "(Lf0/e;II)Lf0/c;", (ctx) => {
        const r = ctx.backup();
        if (r != null) {
            ctx.log(`d(${ctx.arg(1)},${ctx.arg(2)}) 原返回非 null -> ${r}`);
            return r;
        }
        ctx.log(`d(${ctx.arg(1)},${ctx.arg(2)}) 返回 null -> 补 f0.c(18,a,b)`);
        return ctx.construct("f0.c", 18, ctx.arg(1), ctx.arg(2));
    });

    // B1. 浏览器加载入口：file:// URL 不走“拼 http://”的旧逻辑，直接交给 WebView
    api.hook("com.fooview.android.widget.FVWebWidget", "J1",
        "(Ljava/lang/String;Ljava/lang/String;)V", (ctx) => {
            const url = _str(ctx.arg(0)).trim();
            if (_isFileUrl(url)) {
                const self = ctx.self();
                const wv = _getWebView(ctx, self);
                if (wv != null) {
                    ctx.log("J1 file url -> direct loadUrl: " + url);
                    _enableFileAccess(ctx, wv);
                    // 保持与 J1 一致：记录 loadingUrl(i)，供 onPageFinished 使用
                    _setField(self, "i", url);
                    try { ctx.call(self, "S1"); } catch (e1) {}
                    try { ctx.call(self, "X0"); } catch (e2) {}
                    try {
                        ctx.call(wv, "loadUrl", url);
                        return;
                    } catch (e3) {
                        ctx.log("J1 file loadUrl failed: " + e3);
                    }
                }
            }
            ctx.backup();
        });

    // B2. 页面内 file:// 链接/重定向：由当前 WebView 自己加载，不丢给外部应用
    api.hook("com.fooview.android.widget.FVWebWidget", "v1",
        "(Ljava/lang/String;)Z", (ctx) => {
            const url = _str(ctx.arg(0)).trim();
            if (_isFileUrl(url)) {
                const self = ctx.self();
                const wv = _getWebView(ctx, self);
                if (wv != null) {
                    ctx.log("shouldOverrideUrlLoading allow file url: " + url);
                    _enableFileAccess(ctx, wv);
                    _setField(self, "i", url);
                    try {
                        ctx.call(wv, "loadUrl", url);
                        return true;
                    } catch (e) {
                        ctx.log("v1 file loadUrl failed: " + e);
                    }
                }
                return false;
            }
            return ctx.backup();
        });

    // S. 静态方法测试：q5.q1.v0(String)Z（LSPlant 对静态方法不传 this，arg(0) 就是 URL）
    api.hook("q5.q1", "v0", "(Ljava/lang/String;)Z", (ctx) => {
        const url = _str(ctx.arg(0)).trim();
        if (_isFileUrl(url)) {
            ctx.log("v0 static hook: file url -> true: " + url);
            return true;
        }
        return ctx.backup();
    });

    // B3. 地址栏提交：file:// 输入不再走搜索，直接交给浏览器控件加载
    api.hook("n4.e$b0", "c", "(Landroid/view/View;)V", (ctx) => {
        try {
            const self = ctx.self();
            const outer = _getField(self, "d"); // n4.e$b0.d -> n4.e
            if (outer != null && !ctx.callStatic("n4.e", "c0", outer)) {
                const bar = _getField(outer, "h"); // n4.e.h -> FVActionBarWidget
                if (bar != null) {
                    const text = _str(ctx.call(bar, "getTitleBarInputText")).trim();
                    if (_isFileUrl(text)) {
                        const widget = _getField(outer, "e"); // n4.e.e -> FVWebWidget
                        if (widget != null) {
                            ctx.log("address bar file url -> I1: " + text);
                            ctx.call(widget, "I1", text);
                            try { ctx.call(bar, "d0", false); } catch (e1) {}
                            try { ctx.callStatic("q5.z2", "l", ctx.arg(0)); } catch (e2) {}
                            return;
                        }
                    }
                }
            }
        } catch (e) {
            ctx.log("b0.c hook error: " + e);
        }
        ctx.backup();
    });
}
