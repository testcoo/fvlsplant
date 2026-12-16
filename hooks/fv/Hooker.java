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
 * L2 通用 runner：位于外置 dex（files/fv_hooker.dex，含 Rhino 1.9.3 与本类）。
 * 启动时一次性读取并编译外置脚本 files/fv_hook.js（不内嵌、不兜底、不轮询）。
 *
 * 脚本顶层必须提供 onLoad(api)：
 *   api.hook(类名, 方法名, JNI 描述符, function (ctx) { ... })
 * 每个注册的目标都会通过 native 的 lsplant::Hook 安装 hook，回调时分发到对应脚本函数。
 *
 * 回调约定：
 *   - 实例方法：LSPlant 回调 args[0]=this，后面是参数；静态方法：args 只有参数，没有 this 占位。
 *     ctx.argc()/arg(i)/self()/backup()/backupWith() 自动按静态/实例区分。
 *   - 目标解析/安装逐个隔离：单个目标类、方法、描述符失败只记失败项，不影响其余 hook；
 *     至少成功安装 1 个 hook 即视为安装成功。
 *   - 脚本自身错误/指令超限/返回值类型不符 -> 记日志（异常类型+message+cause 链+关键堆栈），
 *     返回目标方法返回类型的默认值（引用类型为 null），不回退调用原方法；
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

    /**
     * 启动时一次：读脚本 + 编译 + 执行 onLoad(api) + 逐个解析并安装 hook。
     * 单个 hook 的注册/解析/安装失败只记录该条失败原因，不影响其余 hook；
     * 至少成功安装 1 个 hook 即返回 true。
     */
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
            logThrowable("读取脚本失败: " + path + " | ", t);
            return false;
        }
        final String source = new String(data, java.nio.charset.StandardCharsets.UTF_8);
        final List<Pending> pending = new ArrayList<Pending>();
        final List<String> rejected = new ArrayList<String>();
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
                rejected.addAll(api.rejected);
                scriptScope = std;
            } catch (LimitError e) {
                nlog("脚本加载失败: " + e.getMessage());
                return false;
            } catch (Throwable t) {
                logThrowable("脚本加载失败: ", t);
                return false;
            } finally {
                Context.exit();
            }
        }
        final int total = pending.size() + rejected.size();
        if (total == 0) {
            nlog("脚本 onLoad 未注册任何 hook: " + path);
            return false;
        }

        Method callback;
        try {
            callback = HookSite.class.getDeclaredMethod("callback", Object[].class);
            callback.setAccessible(true);
        } catch (Throwable t) {
            logThrowable("获取 callback 方法失败: ", t);
            return false;
        }

        final Scriptable scopeRef = scriptScope;
        final List<String> failures = new ArrayList<String>();
        failures.addAll(rejected);
        final List<String> okIds = new ArrayList<String>();
        int idx = 0;
        for (Pending p : pending) {
            idx++;
            final String id = p.id();
            final String pos = idx + "/" + pending.size();
            Resolved r;
            try {
                r = resolve(p);
            } catch (Throwable t) {
                String reason = "解析失败: " + t.getClass().getSimpleName() + ": " + safeMessage(t);
                failures.add(id + " -> " + reason);
                nlog("[失败 " + pos + "] " + id + " | " + reason);
                continue;
            }
            HookSite site = new HookSite(r.id, loader, scopeRef, r.returnType, r.handler, r.isStatic);
            KEEPALIVE.add(site);
            Method backup = null;
            Throwable hookErr = null;
            try {
                synchronized (site.installLock) {
                    backup = hook(r.target, site, callback);
                    if (backup != null) site.backup = backup;
                }
            } catch (Throwable t) {
                hookErr = t;
            }
            if (backup == null) {
                String reason = hookErr != null
                        ? "安装异常: " + hookErr.getClass().getSimpleName() + ": " + safeMessage(hookErr)
                        : "lsplant::Hook 返回 null";
                failures.add(id + " -> " + reason);
                nlog("[失败 " + pos + "] " + id + " | " + reason);
                if (hookErr != null) logThrowable("安装异常堆栈: ", hookErr);
                continue;
            }
            okIds.add(id);
        }
        installed = !okIds.isEmpty();
        nlog("hook 安装完成：成功 " + okIds.size() + " / 失败 " + failures.size() + " / 共 " + total);
        for (int i = 0; i < failures.size(); i++) {
            nlog("  失败项: " + failures.get(i));
        }
        return installed;
    }

    /** 暴露给 onLoad 的注册接口。 */
    public static final class Api {
        private final ClassLoader loader;
        private final List<Pending> pending = new ArrayList<Pending>();
        /** api.hook 参数非法/重复注册的记录（不抛异常，不影响其他 hook）。 */
        private final List<String> rejected = new ArrayList<String>();

        Api(ClassLoader loader) {
            this.loader = loader;
        }

        /** 注册一个 hook。descriptor 为 JNI 方法描述符，例如 d(f0.e,int,int) 对应 "(Lf0/e;II)Lf0/c;"。 */
        public void hook(String className, String methodName, String descriptor, Object handler) {
            String bad = null;
            if (className == null || className.isEmpty()) {
                bad = "className 为空";
            } else if (methodName == null || methodName.isEmpty()) {
                bad = "methodName 为空";
            } else if (descriptor == null || descriptor.isEmpty()) {
                bad = "descriptor 为空";
            } else if (!(handler instanceof Function)) {
                bad = "第 4 个参数必须是函数: "
                        + (handler == null ? "null" : handler.getClass().getName());
            }
            Pending p = null;
            if (bad == null) {
                p = new Pending(className.replace('/', '.'), methodName.trim(), descriptor.trim(),
                        (Function) handler);
                for (Pending e : pending) {
                    if (e.className.equals(p.className) && e.methodName.equals(p.methodName)
                            && e.descriptor.equals(p.descriptor)) {
                        bad = "重复注册同一目标";
                        break;
                    }
                }
            }
            if (bad != null) {
                String id = (className == null ? "?" : className) + "." + (methodName == null ? "?" : methodName)
                        + (descriptor == null ? "?" : descriptor);
                rejected.add(id + " -> api.hook 参数非法: " + bad);
                nlog("api.hook 注册失败: " + id + " | " + bad);
                return;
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
        final boolean isStatic;

        Resolved(String id, Method target, Function handler) {
            this.id = id;
            this.target = target;
            this.returnType = target.getReturnType();
            this.handler = handler;
            this.isStatic = Modifier.isStatic(target.getModifiers());
        }
    }

    private Resolved resolve(Pending p) throws Exception {
        Class<?> cls = findClass(loader, p.className);
        Descriptor d = parseDescriptor(p.descriptor, loader);
        Method m;
        try {
            m = cls.getDeclaredMethod(p.methodName, d.params);
        } catch (NoSuchMethodException e) {
            nlog("类 " + p.className + " 没有方法 " + p.methodName + p.descriptor);
            dumpDeclaredMethods(cls, p.className);
            throw new NoSuchMethodException(p.className + "." + p.methodName + p.descriptor
                    + " 不存在（或参数/描述符不匹配）");
        }
        if (m.getReturnType() != d.returnType) {
            throw new IllegalArgumentException("返回类型不一致: 描述符为 " + d.returnType.getName()
                    + "，实际声明为 " + m.getReturnType().getName());
        }
        m.setAccessible(true);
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

    /** 每个 hook 目标的实例；作为 LSPlant hooker object，靠 this 区分目标。 */
    public static final class HookSite {
        /** 同类回调错误 5 秒内只详细打一次日志。 */
        private static final long ERROR_REPEAT_MS = 5000L;
        private final String id;
        private final ClassLoader loader;
        private final Scriptable scope;
        private final Class<?> returnType;
        private final Function handler;
        private final boolean isStatic;
        final Object installLock = new Object();
        Method backup;
        private String errKey;
        private long errAt;
        private int errSkipped;

        HookSite(String id, ClassLoader loader, Scriptable scope, Class<?> returnType,
                 Function handler, boolean isStatic) {
            this.id = id;
            this.loader = loader;
            this.scope = scope;
            this.returnType = returnType;
            this.handler = handler;
            this.isStatic = isStatic;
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
            // LSPlant：实例方法 args[0] = this，后面是参数；静态方法没有 this 占位，args 只有参数。
            if (args == null) {
                nlog("callback 参数非法(null): " + id);
                return defaultValue(returnType);
            }
            if (!isStatic && args.length < 1) {
                nlog("callback 参数非法(实例方法缺少 this): " + id);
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
                    result = normalizeReturn(this, raw, returnType);
                } catch (Throwable t) {
                    Throwable javaEx = bridgeThrowable(t, ctx.lastBridgeThrowable);
                    if (javaEx != null) {
                        pendingJava = javaEx;
                    } else {
                        String key = t.getClass().getSimpleName() + ": " + safeMessage(t);
                        if (throttleError(key)) logThrowable("脚本异常: ", t);
                    }
                } finally {
                    Context.exit();
                }
            }
            if (pendingJava != null) throw pendingJava;
            return result;
        }

        /** 同类错误只完整打印一次；之后每 5 秒补一行摘要（省略堆栈），5 秒内只计数。JS_LOCK 内调用。 */
        private boolean throttleError(String key) {
            long now = System.currentTimeMillis();
            if (key.equals(errKey)) {
                if (now - errAt < ERROR_REPEAT_MS) {
                    errSkipped++;
                    return false;
                }
                errSkipped++;
                nlog("（同错误已省略详情 " + errSkipped + " 次） " + key);
                errAt = now;
                errSkipped = 0;
                return false;
            }
            errKey = key;
            errAt = now;
            errSkipped = 0;
            return true;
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

    /**
     * Rhino 1.9.3 的 Context.jsToJava(value, Class) 对原始类型不接受装箱值：
     * jsToJava(Boolean.TRUE, boolean.class) 会报 “无法将 true 转换为 boolean”。
     * 统一先转成包装类型再交给 jsToJava，反射调用/返回时由 JVM 自动拆箱。
     */
    private static Class<?> box(Class<?> t) {
        if (t == null || !t.isPrimitive()) return t;
        if (t == Boolean.TYPE) return Boolean.class;
        if (t == Integer.TYPE) return Integer.class;
        if (t == Long.TYPE) return Long.class;
        if (t == Double.TYPE) return Double.class;
        if (t == Float.TYPE) return Float.class;
        if (t == Short.TYPE) return Short.class;
        if (t == Byte.TYPE) return Byte.class;
        if (t == Character.TYPE) return Character.class;
        return t;
    }

    private static Object normalizeReturn(HookSite site, Object raw, Class<?> returnType) {
        if (returnType == Void.TYPE) return null;
        if (raw == null || raw instanceof Undefined || raw == UniqueTag.NOT_FOUND) {
            return defaultValue(returnType);
        }
        if (returnType.isPrimitive()) {
            try {
                Object v = Context.jsToJava(raw, box(returnType));
                return v == null ? defaultValue(returnType) : v;
            } catch (Throwable t) {
                String key = "返回值类型不匹配: 期望 " + returnType.getName()
                        + "，JS->Java 转换失败: " + t;
                if (site.throttleError(key)) nlog(key);
                return defaultValue(returnType);
            }
        }
        try {
            return Context.jsToJava(raw, returnType);
        } catch (Throwable t) {
            String key = "返回值类型不匹配: 期望 " + returnType.getName() + " 实际 "
                    + describeValue(raw) + " | " + t.getMessage();
            if (site.throttleError(key)) nlog(key);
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

    private static String safeMessage(Throwable t) {
        try {
            String m = t.getMessage();
            return m == null ? "" : m;
        } catch (Throwable e) {
            return "(getMessage 失败: " + e.getClass().getName() + ")";
        }
    }

    private static String describeThrowable(Throwable t) {
        StringBuilder sb = new StringBuilder();
        sb.append(t.getClass().getName()).append(": ").append(safeMessage(t));
        if (t instanceof RhinoException) {
            RhinoException re = (RhinoException) t;
            try {
                String details = re.details();
                if (details != null && !details.isEmpty() && !details.equals(safeMessage(t))) {
                    sb.append(" | details=").append(details);
                }
            } catch (Throwable ignored) {
            }
            try {
                sb.append(" @").append(re.sourceName()).append(":").append(re.lineNumber())
                        .append(":").append(re.columnNumber());
            } catch (Throwable ignored) {
            }
        }
        if (t instanceof java.util.MissingResourceException) {
            java.util.MissingResourceException mre = (java.util.MissingResourceException) t;
            try {
                sb.append(" | key=").append(mre.getKey()).append(" baseName=").append(mre.getClassName());
            } catch (Throwable ignored) {
            }
        }
        return sb.toString();
    }

    /**
     * 记录异常：类型 + message + cause 链（最多 8 层）+ 关键堆栈（最多 12 帧）。
     * 不再只打顶层 message，也不会因格式化二次异常吞掉日志。
     */
    private static void logThrowable(String prefix, Throwable t) {
        try {
            if (t == null) {
                nlog(prefix + "(null)");
                return;
            }
            java.util.IdentityHashMap<Throwable, Boolean> seen =
                    new java.util.IdentityHashMap<Throwable, Boolean>();
            StringBuilder sb = new StringBuilder(prefix);
            Throwable cur = t;
            int depth = 0;
            while (cur != null && depth < 8 && seen.put(cur, Boolean.TRUE) == null) {
                sb.append(depth == 0 ? "" : " | Caused by: ");
                sb.append(describeThrowable(cur));
                cur = cur.getCause();
                depth++;
            }
            nlog(sb.toString());
            seen.clear();
            cur = t;
            depth = 0;
            while (cur != null && depth < 8 && seen.put(cur, Boolean.TRUE) == null) {
                logFrames(cur, depth);
                cur = cur.getCause();
                depth++;
            }
        } catch (Throwable ignored) {
        }
    }

    private static void logFrames(Throwable t, int depth) {
        try {
            if (t instanceof RhinoException) {
                try {
                    String ss = ((RhinoException) t).getScriptStackTrace();
                    if (ss != null && !ss.isEmpty() && !"<unknown>".equals(ss)) {
                        String[] lines = ss.split("\n");
                        int lim = Math.min(lines.length, 12);
                        for (int i = 0; i < lim; i++) {
                            nlog("  脚本栈: " + lines[i]);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            StackTraceElement[] st = t.getStackTrace();
            if (st == null || st.length == 0) return;
            int lim = Math.min(st.length, 12);
            String tag = depth == 0 ? "" : " (cause " + depth + ")";
            nlog("  堆栈" + tag + ": " + t.getClass().getName()
                    + (st.length > lim ? "（前 " + lim + "/" + st.length + " 帧）" : ""));
            for (int i = 0; i < lim; i++) {
                nlog("    at " + st[i]);
            }
        } catch (Throwable ignored) {
        }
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
            out[i] = Context.jsToJava(jsArgs[i], box(ptypes[i]));
        }
        return out;
    }

    /**
     * 重载匹配打分（返回 0 表示不可转换，转换结果写入 out[idx]）：
     * 直接类型精确匹配 > 可赋值 > 需 jsToJava 转换；数字按“整数值优先 int/long、带小数优先 double”；
     * 窄化转换降低优先级；null 优先非 Object 类型。
     */
    private static int matchArg(Object v, Class<?> ptype, Object[] out, int idx) {
        Object raw = unwrap(v);
        if (raw == null) {
            if (ptype.isPrimitive()) return 0;
            out[idx] = null;
            if (ptype == Object.class) return 40;
            return ptype.isInterface() ? 45 : 50;
        }
        if (ptype.isPrimitive()) {
            if (raw instanceof Number) {
                int s = numericScore((Number) raw, ptype);
                if (s > 0) {
                    try {
                        out[idx] = Context.jsToJava(raw, box(ptype));
                        return s;
                    } catch (Throwable ignored) {
                    }
                }
            } else if ((ptype == Boolean.TYPE && raw instanceof Boolean)
                    || (ptype == Character.TYPE && raw instanceof Character)) {
                out[idx] = raw;
                return 105;  // 与包装类型精确匹配同分，靠参数签名 tie-break 让 boolean 优先于 Boolean
            }
            try {
                out[idx] = Context.jsToJava(raw, box(ptype));
                return 20;
            } catch (Throwable ignored) {
                return 0;
            }
        }
        if (ptype.isInstance(raw)) {
            out[idx] = raw;
            if (raw.getClass() == ptype) return 105;
            return ptype == Object.class ? 60 : 85;
        }
        try {
            out[idx] = Context.jsToJava(raw, ptype);
            return 30;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /** 数字自然类型等级：byte < short/char < int(含整数值 JS number) < long < float < double。 */
    private static int numericRank(Number n) {
        if (n instanceof Double || n instanceof Float) {
            double d = n.doubleValue();
            boolean integral = !Double.isNaN(d) && !Double.isInfinite(d) && d == Math.rint(d)
                    && !(d == 0.0 && 1.0 / d < 0);
            if (integral && d >= Integer.MIN_VALUE && d <= Integer.MAX_VALUE) return 2;
            if (integral && d >= -0x1p63 && d < 0x1p63) return 3;
            return n instanceof Float ? 4 : 5;
        }
        if (n instanceof Long) return 3;
        if (n instanceof Integer) return 2;
        if (n instanceof Short || n instanceof Byte) return 1;
        return 5;
    }

    private static int numericScore(Number n, Class<?> ptype) {
        int tr;
        if (ptype == Byte.TYPE) tr = 0;
        else if (ptype == Short.TYPE || ptype == Character.TYPE) tr = 1;
        else if (ptype == Integer.TYPE) tr = 2;
        else if (ptype == Long.TYPE) tr = 3;
        else if (ptype == Float.TYPE) tr = 4;
        else if (ptype == Double.TYPE) tr = 5;
        else return 0;
        int nr = numericRank(n);
        int s = 100 - Math.abs(nr - tr) * 8;
        if (tr < nr) s -= 35;
        return Math.max(s, 5);
    }

    private static int matchArgs(Object[] in, Class<?>[] ptypes, Object[] out) {
        int total = 0;
        for (int i = 0; i < ptypes.length; i++) {
            int s = matchArg(in[i], ptypes[i], out, i);
            if (s <= 0) return -1;
            total += s;
        }
        return total;
    }

    private static String paramSig(Class<?>[] ptypes) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ptypes.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(ptypes[i].getName());
        }
        return sb.toString();
    }

    private static String argTypes(Object[] in) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < in.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(describeValue(in[i]));
        }
        return sb.toString();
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

        public boolean isStatic() {
            return site.isStatic;
        }

        public int argc() {
            return site.isStatic ? args.length : (args.length > 1 ? args.length - 1 : 0);
        }

        public Object self() {
            if (site.isStatic) return null;
            return args.length > 0 ? args[0] : null;
        }

        public Object arg(int i) {
            int k = site.isStatic ? i : i + 1;
            return k >= 0 && k < args.length ? args[k] : null;
        }

        /** 以原参数调用原方法；原方法抛出的 Java 异常原样抛出。 */
        public Object backup() throws Throwable {
            Method b = site.backup;
            if (b == null) throw new IllegalStateException("backup 未就绪");
            if (site.isStatic) {
                // 静态方法：LSPlant 传的 args 就是全部参数，没有 this 占位
                return invokeBackup(b, null, args);
            }
            Object[] callArgs = new Object[args.length > 1 ? args.length - 1 : 0];
            if (args.length > 1) System.arraycopy(args, 1, callArgs, 0, callArgs.length);
            return invokeBackup(b, self(), callArgs);
        }

        /** 以新参数调用原方法（参数按原方法参数类型做 JS->Java 转换）；原方法 Java 异常原样抛出。 */
        public Object backupWith(Object... jsArgs) throws Throwable {
            Method b = site.backup;
            if (b == null) throw new IllegalStateException("backup 未就绪");
            Object[] in = jsArgs == null ? new Object[] {null} : jsArgs;
            Class<?>[] ptypes = b.getParameterTypes();
            if (in.length != ptypes.length) {
                throw new IllegalArgumentException("backupWith 参数个数不符: 期望 " + ptypes.length
                        + " 实际 " + in.length);
            }
            Object[] callArgs = convertArgs(in, ptypes);
            return invokeBackup(b, site.isStatic ? null : self(), callArgs);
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

        /** 反射构造对象（按参数精确匹配打分选最优构造器）；失败记日志并返回 null。 */
        public Object construct(String className, Object... jsArgs) throws Throwable {
            Object[] in = jsArgs == null ? new Object[] {null} : jsArgs;
            Class<?> cls = findClass(className);
            Constructor<?> best = null;
            Object[] bestArgs = null;
            int bestScore = -1;
            String bestSig = null;
            boolean bestSyn = true;
            for (Constructor<?> c : cls.getDeclaredConstructors()) {
                Class<?>[] ptypes = c.getParameterTypes();
                if (ptypes.length != in.length) continue;
                Object[] conv = new Object[in.length];
                int score = matchArgs(in, ptypes, conv);
                if (score < 0) continue;
                boolean syn = c.isSynthetic();
                String sig = paramSig(ptypes);
                if (best == null || score > bestScore
                        || (score == bestScore && ((bestSyn && !syn)
                        || (bestSyn == syn && sig.compareTo(bestSig) < 0)))) {
                    best = c;
                    bestArgs = conv;
                    bestScore = score;
                    bestSig = sig;
                    bestSyn = syn;
                }
            }
            if (best == null) {
                nlog("construct " + cls.getName() + "(" + joinArgs(in) + ") 失败：无可用构造"
                        + (in.length > 0 ? "（参数类型: " + argTypes(in) + "）" : ""));
                return null;
            }
            try {
                best.setAccessible(true);
                return best.newInstance(bestArgs);
            } catch (InvocationTargetException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                nlog("construct " + cls.getName() + "(" + joinArgs(bestArgs) + ") 构造抛异常: " + cause);
            } catch (Throwable t) {
                nlog("construct " + cls.getName() + "(" + joinArgs(in) + ") 失败: " + t);
            }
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
            Object[] in = jsArgs == null ? new Object[] {null} : jsArgs;
            Method found = null;
            Object[] convFound = null;
            int bestScore = -1;
            String bestSig = null;
            boolean bestSyn = true;
            for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
                Method[] ms = c.getDeclaredMethods();
                for (int i = 0; i < ms.length; i++) {
                    Method m = ms[i];
                    if (!m.getName().equals(name)) continue;
                    if (Modifier.isStatic(m.getModifiers()) != isStatic) continue;
                    Class<?>[] ptypes = m.getParameterTypes();
                    if (ptypes.length != in.length) continue;
                    Object[] conv = new Object[in.length];
                    int score = matchArgs(in, ptypes, conv);
                    if (score < 0) continue;
                    boolean syn = m.isBridge() || m.isSynthetic();
                    String sig = paramSig(ptypes);
                    if (found == null || score > bestScore
                            || (score == bestScore && ((bestSyn && !syn)
                            || (bestSyn == syn && sig.compareTo(bestSig) < 0)))) {
                        found = m;
                        convFound = conv;
                        bestScore = score;
                        bestSig = sig;
                        bestSyn = syn;
                    }
                }
            }
            if (found == null) {
                throw new NoSuchMethodException(cls.getName() + "." + name + " 无匹配重载(参数个数="
                        + in.length + (in.length > 0 ? "，参数类型=" + argTypes(in) : "") + ")");
            }
            found.setAccessible(true);
            try {
                return found.invoke(isStatic ? null : target, convFound);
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
