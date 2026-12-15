// FV 1.7.0 定时 bug 修复脚本（L2 通用桥，Rhino 1.7.15.1 + ES6）。
// 由 files/fv_hooker.dex 里的 fv.Hooker 在 FV 启动时一次性读取、编译并调用 onLoad(api)；
// 改脚本后强停重开 FV 生效，不需要重跑 CI。
//
// 用法：在 onLoad(api) 里用 api.hook(类名, 方法名, JNI 描述符, 处理函数) 注册要 hook 的 Java 方法。
//   - 类名用点分隔，如 "e0.b"、android 类可用 "android.os.SystemClock"
//   - 描述符为 JNI 描述符，必须与 Java 声明完全一致（含返回类型），如 d(f0.e, int, int) 返回 f0.c -> "(Lf0/e;II)Lf0/c;"
//   - 处理函数接收 ctx，返回值就是被 hook 方法的返回值：
//       ctx.argc() / ctx.arg(i) / ctx.self()
//       ctx.backup() / ctx.backupWith(...)
//       ctx.construct(cls, ...) / ctx.call(obj, method, ...) / ctx.callStatic(cls, method, ...)
//       ctx.findClass(name) / ctx.log(msg)
// 详细说明见 docs/JS_HOOK_API.md。
function onLoad(api) {
    api.hook("e0.b", "d", "(Lf0/e;II)Lf0/c;", (ctx) => {
        const r = ctx.backup();
        if (r != null) {
            ctx.log(`d(${ctx.arg(1)},${ctx.arg(2)}) 原返回非 null -> ${r}`);
            return r;
        }
        ctx.log(`d(${ctx.arg(1)},${ctx.arg(2)}) 返回 null -> 补 f0.c(18,a,b)`);
        return ctx.construct("f0.c", 18, ctx.arg(1), ctx.arg(2));
    });
}
