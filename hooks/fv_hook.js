// FV 1.7.0 定时 bug 修复脚本。
// 由 files/fv_hooker.dex 里的 fv.Hooker 在 FV 启动时读取并编译一次（之后改脚本需强停重开 FV）。
// 目标：e0.b.d(f0.e, int a, int b) 返回 null 时，补 new f0.c(18, a, b)。
// 桥接对象 ctx：ctx.argc() / ctx.arg(i)（0 基，不含 this）/ ctx.self() / ctx.backup() / ctx.newEvent(a,b) / ctx.log(s)
function handle(ctx) {
    var r = ctx.backup();
    if (r != null) {
        ctx.log("d(" + ctx.arg(1) + "," + ctx.arg(2) + ") 原返回非 null -> " + r);
        return r;
    }
    ctx.log("d(" + ctx.arg(1) + "," + ctx.arg(2) + ") 返回 null -> 补 f0.c(18,a,b)");
    return ctx.newEvent(ctx.arg(1), ctx.arg(2));
}
