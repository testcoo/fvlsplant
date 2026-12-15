package fv;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

import org.mozilla.javascript.Context;
import org.mozilla.javascript.ContextFactory;
import org.mozilla.javascript.Function;
import org.mozilla.javascript.JavaScriptException;
import org.mozilla.javascript.RhinoException;
import org.mozilla.javascript.Script;
import org.mozilla.javascript.Scriptable;
import org.mozilla.javascript.ScriptableObject;
import org.mozilla.javascript.Undefined;
import org.mozilla.javascript.UniqueTag;
import org.mozilla.javascript.WrappedException;
import org.mozilla.javascript.Wrapper;

/**
 * B 方案 runner：位于外置 dex（files/fv_hooker.dex，含 Rhino 1.7.15.1 与本类）。
 * 启动时一次性读取并编译外置脚本 files/fv_hook.js（不内嵌、不兜底）。
 * 回调约定：
 *   - 脚本自身错误/指令超限/返回值类型不符 -> 记日志，返回 null（不回退原方法）；
 *   - backup()/newEvent() 原方法自身抛出的 Java 异常 -> 解包原样重抛。
 */
public class Hooker {
    private static final int MAX_INSTRUCTIONS = 20_000_000;
    private static final int OBSERVE_STEP = 100_000;

    private static native void log(String msg);
    private static native String scriptPath();

    private static final class LimitError extends Error {
        private static final long serialVersionUID = 1L;
        LimitError() { super("指令数超过上限 " + MAX_INSTRUCTIONS); }
    }

    private static final class Budget extends ThreadLocal<int[]> {
        @Override
        protected int[] initialValue() { return new int[] {0}; }
    }

    private static final Budget g_used = new Budget();

    private static final class LimitedFactory extends ContextFactory {
        @Override
        protected Context makeContext() {
            Context cx = super.makeContext();
            cx.setOptimizationLevel(-1);
            cx.setInstructionObserverThreshold(OBSERVE_STEP);
            return cx;
        }

        @Override
        protected void observeInstructionCount(Context cx, int instructionCount) {
            int[] used = g_used.get();
            used[0] += instructionCount;
            if (used[0] > MAX_INSTRUCTIONS) throw new LimitError();
        }
    }

    private static final LimitedFactory FACTORY = new LimitedFactory();

    private final Class<?> evtClass;
    private Method backup;
    private Scriptable scope;
    private Function handle;
    private boolean prepared;

    public Hooker(Class<?> evtClass) {
        this.evtClass = evtClass;
    }

    public void setBackup(Method m) {
        this.backup = m;
    }

    /** 启动时一次：读脚本 + 编译 + 校验 handle。之后回调直接执行已编译对象，不再读盘。 */
    public boolean prepare() {
        if (prepared) return true;
        String path = scriptPath();
        if (path == null || path.isEmpty()) {
            nlog("脚本路径为空，放弃");
            return false;
        }
        byte[] data;
        try {
            data = readFile(path);
        } catch (Throwable t) {
            nlog("读取脚本失败: " + path + " | " + t);
            return false;
        }
        String source = new String(data, java.nio.charset.StandardCharsets.UTF_8);
        synchronized (this) {
            Context cx = FACTORY.enterContext();
            try {
                cx.setOptimizationLevel(-1);
                g_used.get()[0] = 0;
                ScriptableObject std = cx.initStandardObjects();
                Script script = cx.compileString(source, path, 1, null);
                script.exec(cx, std);
                Object fn = ScriptableObject.getProperty(std, "handle");
                if (!(fn instanceof Function)) {
                    nlog("脚本缺少 handle(ctx) 函数: " + path);
                    return false;
                }
                scope = std;
                handle = (Function) fn;
                prepared = true;
                nlog("脚本已编译: " + path + " | " + data.length + " 字节 | handle 就绪");
                return true;
            } catch (RhinoException re) {
                nlog("脚本加载失败: " + describeRhino(re));
                return false;
            } catch (Throwable t) {
                nlog("脚本加载异常: " + t.getClass().getName() + ": " + t.getMessage());
                return false;
            } finally {
                Context.exit();
            }
        }
    }

    /** LSPlant 回调入口。 */
    public Object callback(Object[] args) throws Throwable {
        Method b = backup;
        if (!prepared || handle == null || b == null || args == null || args.length < 4) {
            nlog("callback 前置条件异常: prepared=" + prepared + ", handle=" + (handle != null)
                    + ", backup=" + (b != null) + ", argc=" + (args == null ? -1 : args.length));
            return null;
        }
        Object result = null;
        Throwable pendingJava = null;
        Ctx ctx = new Ctx(evtClass, args, b);
        synchronized (this) {
            Context cx = FACTORY.enterContext();
            try {
                cx.setOptimizationLevel(-1);
                g_used.get()[0] = 0;
                Object jsArg = Context.javaToJS(ctx, scope);
                Object raw = handle.call(cx, scope, scope, new Object[] {jsArg});
                result = normalizeReturn(raw, b.getReturnType());
            } catch (LimitError e) {
                nlog("脚本异常: " + e.getMessage());
                result = null;
            } catch (Throwable t) {
                Throwable javaEx = bridgeThrowable(t, ctx.lastBridgeThrowable);
                if (javaEx != null) {
                    pendingJava = javaEx;
                } else if (t instanceof RhinoException) {
                    nlog("脚本异常: " + describeRhino((RhinoException) t));
                    result = null;
                } else {
                    nlog("脚本异常(非 Rhino): " + t.getClass().getName() + ": " + t.getMessage());
                    result = null;
                }
            } finally {
                Context.exit();
            }
        }
        if (pendingJava != null) throw pendingJava;
        return result;
    }

    private static boolean containsThrowable(Throwable t, Throwable target, int depth) {
        if (t == null || target == null || depth > 16) return false;
        if (t == target) return true;
        if (t instanceof WrappedException) {
            if (containsThrowable(((WrappedException) t).getWrappedException(), target, depth + 1)) {
                return true;
            }
        }
        if (t instanceof JavaScriptException) {
            Object v = ((JavaScriptException) t).getValue();
            if (v instanceof Throwable && containsThrowable((Throwable) v, target, depth + 1)) {
                return true;
            }
            if (v instanceof Wrapper) {
                Object u = ((Wrapper) v).unwrap();
                if (u instanceof Throwable && containsThrowable((Throwable) u, target, depth + 1)) {
                    return true;
                }
            }
        }
        return containsThrowable(t.getCause(), target, depth + 1);
    }

    private static Throwable bridgeThrowable(Throwable t, Throwable stored) {
        return stored != null && containsThrowable(t, stored, 0) ? stored : null;
    }

    private Object normalizeReturn(Object raw, Class<?> returnType) {
        if (raw == null || raw instanceof Undefined || raw == UniqueTag.NOT_FOUND) return null;
        Object val;
        try {
            val = Context.jsToJava(raw, Object.class);
        } catch (Throwable t) {
            nlog("返回值 JS->Java 转换失败: " + t);
            return null;
        }
        if (val == null || val instanceof Undefined) return null;
        if (returnType == null) return val;
        if (returnType.isPrimitive()) {
            nlog("返回值类型不支持原始类型: " + returnType.getName());
            return null;
        }
        if (!returnType.isInstance(val)) {
            nlog("返回值类型不匹配: 期望 " + returnType.getName() + " 实际 " + val.getClass().getName());
            return null;
        }
        return val;
    }

    private static String describeRhino(RhinoException re) {
        String msg;
        try {
            msg = re.details();
        } catch (Throwable t) {
            msg = null;
        }
        if (msg == null || msg.isEmpty()) msg = re.getMessage();
        return re.getClass().getSimpleName() + ": " + msg + " @" + re.sourceName() + ":"
                + re.lineNumber() + ":" + re.columnNumber();
    }

    private static byte[] readFile(String path) throws IOException {
        File f = new File(path);
        long len = f.length();
        if (!f.isFile() || len <= 0) throw new IOException("脚本不存在或为空: " + path);
        if (len > (4L << 20)) throw new IOException("脚本过大: " + len + " 字节");
        byte[] buf = new byte[(int) len];
        int off = 0;
        FileInputStream in = new FileInputStream(f);
        try {
            while (off < buf.length) {
                int r = in.read(buf, off, buf.length - off);
                if (r < 0) break;
                off += r;
            }
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
        if (off == buf.length) return buf;
        byte[] out = new byte[off];
        System.arraycopy(buf, 0, out, 0, off);
        return out;
    }

    private static void nlog(String msg) {
        try {
            log(msg);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 暴露给 JS 的桥（由 Rhino 反射调用）：
     *   ctx.argc() / ctx.arg(i) / ctx.self() / ctx.backup() / ctx.newEvent(a,b) / ctx.log(s)
     */
    public static final class Ctx {
        private final Class<?> evtClass;
        private final Object[] args;
        private final Method backup;
        Throwable lastBridgeThrowable;

        Ctx(Class<?> evtClass, Object[] args, Method backup) {
            this.evtClass = evtClass;
            this.args = args;
            this.backup = backup;
        }

        public int argc() {
            return args.length > 1 ? args.length - 1 : 0;
        }

        public Object self() {
            return args.length > 0 ? args[0] : null;
        }

        public Object arg(int i) {
            int k = i + 1;
            return k >= 0 && k < args.length ? args[k] : null;
        }

        public Object backup() throws Throwable {
            Object[] callArgs = new Object[args.length - 1];
            System.arraycopy(args, 1, callArgs, 0, callArgs.length);
            try {
                return backup.invoke(self(), callArgs);
            } catch (InvocationTargetException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                lastBridgeThrowable = cause;
                throw cause;
            }
        }

        public Object newEvent(Object a, Object b) {
            int ai = asInt(a, "a");
            int bi = asInt(b, "b");
            Throwable last = null;
            for (Constructor<?> c : evtClass.getDeclaredConstructors()) {
                if (c.getParameterCount() != 3) continue;
                try {
                    c.setAccessible(true);
                    Object ev = c.newInstance(18, ai, bi);
                    nlog("f0.c(18," + ai + "," + bi + ") 构造成功 -> " + ev);
                    return ev;
                } catch (IllegalArgumentException e) {
                    last = e;
                } catch (InvocationTargetException e) {
                    last = e.getCause() != null ? e.getCause() : e;
                    nlog("f0.c 构造抛异常: " + last);
                } catch (Throwable t) {
                    last = t;
                }
            }
            nlog("f0.c 构造失败：没有可用的 3 参构造" + (last != null ? " (" + last + ")" : ""));
            return null;
        }

        public void log(String msg) {
            nlog("js: " + msg);
        }

        private static int asInt(Object v, String name) {
            if (v instanceof Number) return ((Number) v).intValue();
            if (v instanceof CharSequence) return Integer.parseInt(v.toString());
            throw new IllegalArgumentException("参数 " + name + " 不是数字: " + v);
        }
    }
}
