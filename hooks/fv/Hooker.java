package fv;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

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
 * L2 通用 runner：位于外置 dex（files/fv_hooker.dex，含 Rhino 1.7.15.1 与本类）。
 * 启动时一次性读取并编译外置脚本 files/fv_hook.js（不内嵌、不兜底、不轮询）。
 *
 * 脚本顶层必须提供 onLoad(api)：
 *   api.hook(类名, 方法名, JNI 描述符, function (ctx) { ... })
 * 每个注册的目标都会通过 native 的 lsplant::Hook 安装 hook，回调时分发到对应脚本函数。
 *
 * 回调约定：
 *   - 脚本自身错误/指令超限/返回值类型不符 -> 记日志，返回目标方法返回类型的默认值（引用类型为 null），
 *     不回退调用原方法；
 *   - ctx.backup()/ctx.backupWith() 中原方法自身抛出的 Java 异常 -> 解包原样重抛；
 *   - 其他 bridge 方法（construct/call/callStatic）抛出的 Java 异常未捕获时按脚本异常处理。
 */
public class Hooker {
    private static final int MAX_INSTRUCTIONS = 20_000_000;
    private static final int OBSERVE_STEP = 100_000;

    private static native void log(String msg);
    private static native String scriptPath();
    /** native 实现：调用 lsplant::Hook(target, site, callback)，成功返回 backup Method。 */
    private static native Method hook(Method target, Object site, Method callback);

    private static final Object JS_LOCK = new Object();
    /** 保活：防止 HookSite / scope 被 GC。 */
    private static final List<Object> KEEPALIVE = new ArrayList<Object>();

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
            cx.setLanguageVersion(Context.VERSION_ES6);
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

    private final ClassLoader loader;
    private boolean installed;

    public Hooker(ClassLoader loader) {
        this.loader = loader;
    }

    /** 启动时一次：读脚本 + 编译 + 执行 onLoad(api) + 解析全部目标 + 逐个安装 hook。 */
    public boolean install() {
        if (installed) return true;
        if (loader == null) {
            nlog("app ClassLoader 为空，放弃");
            return false;
        }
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
        final String source = new String(data, java.nio.charset.StandardCharsets.UTF_8);
        final List<Pending> pending = new ArrayList<Pending>();
        Scriptable scriptScope = null;
        synchronized (JS_LOCK) {
            Context cx = FACTORY.enterContext();
            try {
                cx.setOptimizationLevel(-1);
                cx.setLanguageVersion(Context.VERSION_ES6);
                g_used.get()[0] = 0;
                ScriptableObject std = cx.initStandardObjects();
                Script script = cx.compileString(source, path, 1, null);
                script.exec(cx, std);
                Object onLoadObj = ScriptableObject.getProperty(std, "onLoad");
                if (!(onLoadObj instanceof Function)) {
                    nlog("脚本缺少 onLoad(api) 函数: " + path);
                    return false;
                }
                Api api = new Api(loader);
                Function onLoad = (Function) onLoadObj;
                onLoad.call(cx, std, std, new Object[] {Context.javaToJS(api, std)});
                pending.addAll(api.pending);
                scriptScope = std;
                nlog("脚本已编译: " + path + " | " + data.length + " 字节 | 注册 " + pending.size()
                        + " 个 hook");
            } catch (LimitError e) {
                nlog("脚本加载失败: " + e.getMessage());
                return false;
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
        if (pending.isEmpty()) {
            nlog("脚本 onLoad 未注册任何 hook: " + path);
            return false;
        }

        // 先把所有目标解析完，任何一个失败都整体不安装 hook。
        final List<Resolved> resolved = new ArrayList<Resolved>();
        for (Pending p : pending) {
            try {
                Resolved r = resolve(p);
                if (r == null) {
                    nlog("目标解析失败，放弃安装全部 hook: " + p.id());
                    return false;
                }
                resolved.add(r);
            } catch (Throwable t) {
                nlog("目标解析异常，放弃安装全部 hook: " + p.id() + " | " + t);
                return false;
            }
        }

        Method callback;
        try {
            callback = HookSite.class.getDeclaredMethod("callback", Object[].class);
            callback.setAccessible(true);
        } catch (Throwable t) {
            nlog("获取 callback 方法失败: " + t);
            return false;
        }

        final Scriptable scopeRef = scriptScope;
        int okCount = 0;
        for (Resolved r : resolved) {
            HookSite site = new HookSite(r.id, loader, scopeRef, r.returnType, r.handler);
            KEEPALIVE.add(site);
            nlog("调用 lsplant::Hook(" + r.id + ") ...");
            Method backup = null;
            try {
                synchronized (site.installLock) {
                    backup = hook(r.target, site, callback);
                    if (backup != null) site.backup = backup;
                }
            } catch (Throwable t) {
                nlog("lsplant::Hook 异常 " + r.id + ": " + t);
            }
            if (backup == null) {
                nlog("hook 安装失败: " + r.id + "（已成功 " + okCount + "/" + resolved.size() + "）");
                return false;
            }
            okCount++;
            nlog("hook 安装成功！" + r.id + " backup=0x"
                    + Integer.toHexString(System.identityHashCode(backup)));
        }
        installed = true;
        nlog("全部 hook 安装完成，共 " + okCount + " 个: " + describeResolved(resolved));
        return true;
    }

    private static String describeResolved(List<Resolved> list) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(list.get(i).id);
        }
        return sb.toString();
    }

    /** 暴露给 onLoad 的注册接口。 */
    public static final class Api {
        private final ClassLoader loader;
        private final List<Pending> pending = new ArrayList<Pending>();

        Api(ClassLoader loader) {
            this.loader = loader;
        }

        /** 注册一个 hook。descriptor 为 JNI 方法描述符，例如 d(f0.e,int,int) 对应 "(Lf0/e;II)Lf0/e;"。 */
        public void hook(String className, String methodName, String descriptor, Object handler) {
            if (className == null || className.isEmpty() || methodName == null || methodName.isEmpty()
                    || descriptor == null || descriptor.isEmpty()) {
                throw new IllegalArgumentException("api.hook 参数不能为空");
            }
            if (!(handler instanceof Function)) {
                throw new IllegalArgumentException("api.hook 第 4 个参数必须是函数: "
                        + (handler == null ? "null" : handler.getClass().getName()));
            }
            Pending p = new Pending(className.replace('/', '.'), methodName.trim(), descriptor.trim(),
                    (Function) handler);
            for (Pending e : pending) {
                if (e.className.equals(p.className) && e.methodName.equals(p.methodName)
                        && e.descriptor.equals(p.descriptor)) {
                    throw new IllegalArgumentException("重复注册 hook: " + p.id());
                }
            }
            pending.add(p);
        }

        public Class<?> findClass(String name) throws ClassNotFoundException {
            return Hooker.findClass(loader, name);
        }

        public void log(String msg) {
            nlog("js: " + msg);
        }
    }

    private static final class Pending {
        final String className;
        final String methodName;
        final String descriptor;
        final Function handler;

        Pending(String className, String methodName, String descriptor, Function handler) {
            this.className = className;
            this.methodName = methodName;
            this.descriptor = descriptor;
            this.handler = handler;
        }

        String id() {
            return className + "." + methodName + descriptor;
        }
    }

    private static final class Resolved {
        final String id;
        final Method target;
        final Class<?> returnType;
        final Function handler;

        Resolved(String id, Method target, Function handler) {
            this.id = id;
            this.target = target;
            this.returnType = target.getReturnType();
            this.handler = handler;
        }
    }

    private Resolved resolve(Pending p) throws Exception {
        Class<?> cls = findClass(loader, p.className);
        nlog("已加载类 " + p.className + " -> 0x" + hexOf(cls));
        Descriptor d = parseDescriptor(p.descriptor, loader);
        Method m;
        try {
            m = cls.getDeclaredMethod(p.methodName, d.params);
        } catch (NoSuchMethodException e) {
            nlog("类 " + p.className + " 没有方法 " + p.methodName + p.descriptor);
            dumpDeclaredMethods(cls, p.className);
            return null;
        }
        if (m.getReturnType() != d.returnType) {
            nlog("方法 " + p.className + "." + p.methodName + p.descriptor + " 返回类型不一致: 实际 "
                    + m.getReturnType().getName());
            return null;
        }
        m.setAccessible(true);
        nlog("找到目标方法 " + p.id() + " -> 0x" + hexOf(m));
        return new Resolved(p.id(), m, p.handler);
    }

    private static void dumpDeclaredMethods(Class<?> cls, String clsName) {
        try {
            Method[] ms = cls.getDeclaredMethods();
            int limit = Math.min(ms.length, 32);
            nlog(clsName + " 声明方法共 " + ms.length + " 个" + (ms.length > limit ? "（列前 32 个）" : ""));
            for (int i = 0; i < limit; i++) {
                nlog("  " + ms[i].toString());
            }
        } catch (Throwable t) {
            nlog("列出 " + clsName + " 方法失败: " + t);
        }
    }

    private static final class Descriptor {
        final Class<?>[] params;
        final Class<?> returnType;

        Descriptor(Class<?>[] params, Class<?> returnType) {
            this.params = params;
            this.returnType = returnType;
        }
    }

    private static Descriptor parseDescriptor(String desc, ClassLoader loader) throws Exception {
        if (!desc.startsWith("(")) throw new IllegalArgumentException("描述符必须以 ( 开头: " + desc);
        int close = desc.indexOf(')');
        if (close < 0) throw new IllegalArgumentException("描述符缺少 ): " + desc);
        String paramsPart = desc.substring(1, close);
        String retPart = desc.substring(close + 1);
        if (retPart.isEmpty()) throw new IllegalArgumentException("描述符缺少返回类型: " + desc);
        List<String> tokens = splitTypes(paramsPart, desc);
        Class<?>[] params = new Class<?>[tokens.size()];
        for (int i = 0; i < tokens.size(); i++) params[i] = typeOf(tokens.get(i), loader);
        Class<?> ret = typeOf(retPart, loader);
        return new Descriptor(params, ret);
    }

    private static List<String> splitTypes(String s, String full) {
        List<String> out = new ArrayList<String>();
        int i = 0;
        while (i < s.length()) {
            int start = i;
            while (i < s.length() && s.charAt(i) == '[') i++;
            if (i >= s.length()) throw new IllegalArgumentException("描述符非法: " + full);
            char c = s.charAt(i);
            if (c == 'L') {
                int semi = s.indexOf(';', i);
                if (semi < 0) throw new IllegalArgumentException("描述符非法（L 缺 ;）: " + full);
                i = semi + 1;
            } else {
                i++;
            }
            out.add(s.substring(start, i));
        }
        return out;
    }

    private static Class<?> typeOf(String token, ClassLoader loader) throws Exception {
        char c = token.charAt(0);
        if (token.length() == 1) {
            switch (c) {
                case 'V': return Void.TYPE;
                case 'Z': return Boolean.TYPE;
                case 'B': return Byte.TYPE;
                case 'C': return Character.TYPE;
                case 'S': return Short.TYPE;
                case 'I': return Integer.TYPE;
                case 'J': return Long.TYPE;
                case 'F': return Float.TYPE;
                case 'D': return Double.TYPE;
                default: throw new IllegalArgumentException("不支持的描述符类型: " + token);
            }
        }
        if (c == 'L' && token.endsWith(";")) {
            String name = token.substring(1, token.length() - 1).replace('/', '.');
            return Class.forName(name, false, loader);
        }
        if (c == '[') {
            return Class.forName(token.replace('/', '.'), false, loader);
        }
        throw new IllegalArgumentException("不支持的描述符类型: " + token);
    }

    private static Class<?> findClass(ClassLoader loader, String name) throws ClassNotFoundException {
        String n = name.replace('/', '.');
        return Class.forName(n, false, loader);
    }

    private static String hexOf(Object o) {
        return Integer.toHexString(System.identityHashCode(o));
    }

    /** 每个 hook 目标的实例；作为 LSPlant hooker object，靠 this 区分目标。 */
    public static final class HookSite {
        private final String id;
        private final ClassLoader loader;
        private final Scriptable scope;
        private final Class<?> returnType;
        private final Function handler;
        final Object installLock = new Object();
        Method backup;

        HookSite(String id, ClassLoader loader, Scriptable scope, Class<?> returnType,
                 Function handler) {
            this.id = id;
            this.loader = loader;
            this.scope = scope;
            this.returnType = returnType;
            this.handler = handler;
        }

        /** LSPlant 回调入口（由 native 通过反射 Method 调用）。 */
        public Object callback(Object[] args) throws Throwable {
            Method b;
            synchronized (installLock) {
                b = backup;
            }
            if (b == null) {
                nlog("callback 时 backup 未就绪: " + id);
                return defaultValue(returnType);
            }
            if (args == null || args.length < 1) {
                nlog("callback 参数非法: " + id);
                return defaultValue(returnType);
            }
            Ctx ctx = new Ctx(this, args);
            Object result = defaultValue(returnType);
            Throwable pendingJava = null;
            synchronized (JS_LOCK) {
                Context cx = FACTORY.enterContext();
                try {
                    cx.setOptimizationLevel(-1);
                    cx.setLanguageVersion(Context.VERSION_ES6);
                    g_used.get()[0] = 0;
                    Object jsArg = Context.javaToJS(ctx, scope);
                    Object raw = handler.call(cx, scope, scope, new Object[] {jsArg});
                    result = normalizeReturn(raw, returnType);
                } catch (LimitError e) {
                    nlog("脚本异常: " + e.getMessage());
                } catch (Throwable t) {
                    Throwable javaEx = bridgeThrowable(t, ctx.lastBridgeThrowable);
                    if (javaEx != null) {
                        pendingJava = javaEx;
                    } else if (t instanceof RhinoException) {
                        nlog("脚本异常: " + describeRhino((RhinoException) t));
                    } else {
                        nlog("脚本异常(非 Rhino): " + t.getClass().getName() + ": " + t.getMessage());
                    }
                } finally {
                    Context.exit();
                }
            }
            if (pendingJava != null) throw pendingJava;
            return result;
        }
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

    private static Object normalizeReturn(Object raw, Class<?> returnType) {
        if (returnType == Void.TYPE) return null;
        if (raw == null || raw instanceof Undefined || raw == UniqueTag.NOT_FOUND) {
            return defaultValue(returnType);
        }
        if (returnType.isPrimitive()) {
            try {
                return Context.jsToJava(raw, returnType);
            } catch (Throwable t) {
                nlog("返回值类型不匹配: 期望 " + returnType.getName() + "，JS->Java 转换失败: " + t);
                return defaultValue(returnType);
            }
        }
        try {
            return Context.jsToJava(raw, returnType);
        } catch (Throwable t) {
            nlog("返回值类型不匹配: 期望 " + returnType.getName() + " 实际 " + describeValue(raw)
                    + " | " + t.getMessage());
            return null;
        }
    }

    private static String describeValue(Object raw) {
        Object v = raw;
        if (v instanceof Wrapper) {
            Object u = ((Wrapper) v).unwrap();
            if (u != null) v = u;
        }
        if (v instanceof CharSequence) return "JS string";
        if (v instanceof Number) return "JS number(" + v + ")";
        if (v instanceof Boolean) return "JS boolean(" + v + ")";
        if (v instanceof Function) return "JS function";
        if (v instanceof Scriptable) return "JS object";
        return v.getClass().getName();
    }

    private static Object defaultValue(Class<?> t) {
        if (t == Integer.TYPE) return Integer.valueOf(0);
        if (t == Long.TYPE) return Long.valueOf(0L);
        if (t == Boolean.TYPE) return Boolean.FALSE;
        if (t == Double.TYPE) return Double.valueOf(0d);
        if (t == Float.TYPE) return Float.valueOf(0f);
        if (t == Short.TYPE) return Short.valueOf((short) 0);
        if (t == Byte.TYPE) return Byte.valueOf((byte) 0);
        if (t == Character.TYPE) return Character.valueOf('\0');
        return null;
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

    private static Object unwrap(Object v) {
        int guard = 0;
        while (v instanceof Wrapper && guard++ < 8) {
            Object u = ((Wrapper) v).unwrap();
            if (u == v) break;
            v = u;
        }
        return v;
    }

    private static Object[] convertArgs(Object[] jsArgs, Class<?>[] ptypes) {
        Object[] out = new Object[ptypes.length];
        for (int i = 0; i < ptypes.length; i++) {
            out[i] = Context.jsToJava(jsArgs[i], ptypes[i]);
        }
        return out;
    }

    private static String joinArgs(Object[] args) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < args.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(args[i]);
        }
        return sb.toString();
    }

    /**
     * 暴露给 JS 回调的桥对象：
     *   argc() / arg(i) / self() / backup() / backupWith(...) /
     *   construct(cls, ...) / call(obj, method, ...) / callStatic(cls, method, ...) /
     *   findClass(name) / log(msg)
     */
    public static final class Ctx {
        private final HookSite site;
        private final Object[] args;
        Throwable lastBridgeThrowable;

        Ctx(HookSite site, Object[] args) {
            this.site = site;
            this.args = args;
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

        /** 以原参数调用原方法；原方法抛出的 Java 异常原样抛出。 */
        public Object backup() throws Throwable {
            Method b = site.backup;
            if (b == null) throw new IllegalStateException("backup 未就绪");
            Object[] callArgs = new Object[args.length - 1];
            System.arraycopy(args, 1, callArgs, 0, callArgs.length);
            return invokeBackup(b, self(), callArgs);
        }

        /** 以新参数调用原方法（参数按原方法参数类型做 JS->Java 转换）；原方法 Java 异常原样抛出。 */
        public Object backupWith(Object... jsArgs) throws Throwable {
            Method b = site.backup;
            if (b == null) throw new IllegalStateException("backup 未就绪");
            Object[] in = jsArgs == null ? new Object[0] : jsArgs;
            Class<?>[] ptypes = b.getParameterTypes();
            if (in.length != ptypes.length) {
                throw new IllegalArgumentException("backupWith 参数个数不符: 期望 " + ptypes.length
                        + " 实际 " + in.length);
            }
            Object[] callArgs = convertArgs(in, ptypes);
            return invokeBackup(b, self(), callArgs);
        }

        private Object invokeBackup(Method b, Object self, Object[] callArgs) throws Throwable {
            try {
                return b.invoke(self, callArgs);
            } catch (InvocationTargetException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                lastBridgeThrowable = cause;
                throw cause;
            }
        }

        /** 反射构造对象（按参数个数 + 类型可转换匹配构造器）；全部失败记日志并返回 null。 */
        public Object construct(String className, Object... jsArgs) throws Throwable {
            Object[] in = jsArgs == null ? new Object[0] : jsArgs;
            Class<?> cls = findClass(className);
            Throwable last = null;
            for (Constructor<?> c : cls.getDeclaredConstructors()) {
                Class<?>[] ptypes = c.getParameterTypes();
                if (ptypes.length != in.length) continue;
                Object[] conv;
                try {
                    conv = convertArgs(in, ptypes);
                } catch (Throwable t) {
                    last = t;
                    continue;
                }
                try {
                    c.setAccessible(true);
                    Object obj = c.newInstance(conv);
                    nlog("construct " + cls.getName() + "(" + joinArgs(conv) + ") 成功 -> " + obj);
                    return obj;
                } catch (IllegalArgumentException e) {
                    last = e;
                } catch (InvocationTargetException e) {
                    last = e.getCause() != null ? e.getCause() : e;
                    nlog("construct " + cls.getName() + "(" + joinArgs(conv) + ") 构造抛异常: " + last);
                } catch (Throwable t) {
                    last = t;
                }
            }
            nlog("construct " + cls.getName() + "(" + joinArgs(in) + ") 失败：无可用构造"
                    + (last != null ? " (" + last + ")" : ""));
            return null;
        }

        /** 反射调用实例方法（含私有，沿父类链查找）；Java 异常解包后抛出。 */
        public Object call(Object target, String methodName, Object... jsArgs) throws Throwable {
            if (target == null) throw new IllegalArgumentException("call 目标为 null");
            Object t = unwrap(target);
            return invokeMethod(t, t.getClass(), methodName, jsArgs, false);
        }

        /** 反射调用静态方法（含私有）。 */
        public Object callStatic(String className, String methodName, Object... jsArgs) throws Throwable {
            Class<?> cls = findClass(className);
            return invokeMethod(null, cls, methodName, jsArgs, true);
        }

        private Object invokeMethod(Object target, Class<?> cls, String name, Object[] jsArgs,
                                    boolean isStatic) throws Throwable {
            if (name == null || name.isEmpty()) throw new IllegalArgumentException("方法名为空");
            Object[] in = jsArgs == null ? new Object[0] : jsArgs;
            Method found = null;
            Object[] convFound = null;
            Throwable last = null;
            for (Class<?> c = cls; c != null && found == null; c = c.getSuperclass()) {
                Method[] ms = c.getDeclaredMethods();
                for (int i = 0; i < ms.length; i++) {
                    Method m = ms[i];
                    if (!m.getName().equals(name)) continue;
                    if (Modifier.isStatic(m.getModifiers()) != isStatic) continue;
                    Class<?>[] ptypes = m.getParameterTypes();
                    if (ptypes.length != in.length) continue;
                    Object[] conv;
                    try {
                        conv = convertArgs(in, ptypes);
                    } catch (Throwable t) {
                        last = t;
                        continue;
                    }
                    found = m;
                    convFound = conv;
                    break;
                }
            }
            if (found == null) {
                throw new NoSuchMethodException(cls.getName() + "." + name + " 无匹配重载(参数个数="
                        + in.length + ")" + (last != null ? " last=" + last : ""));
            }
            found.setAccessible(true);
            try {
                Object result = found.invoke(isStatic ? null : target, convFound);
                nlog("call " + cls.getName() + "." + name + " -> " + result);
                return result;
            } catch (InvocationTargetException e) {
                throw e.getCause() != null ? e.getCause() : e;
            }
        }

        public Class<?> findClass(String name) throws ClassNotFoundException {
            return Hooker.findClass(site.loader, name);
        }

        public void log(String msg) {
            nlog("js: " + msg);
        }
    }
}
