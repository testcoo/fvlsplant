package fv;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * 回调类：由 liburldb.so 内嵌 dex 加载，LSPlant 生成 hook 桩后转调这里的 callback(Object[])。
 * 修复 FV 1.7.0 定时 bug：e0.b.d(f0.e,int,int) 返回 null 时补 new f0.c(18, a, b)。
 */
public class Hooker {
    private static native void log(String msg);

    private final Class<?> evtClass;
    private Method backup;

    public Hooker(Class<?> evtClass) {
        this.evtClass = evtClass;
    }

    public void setBackup(Method m) {
        this.backup = m;
    }

    public Object callback(Object[] args) throws Throwable {
        Method b = this.backup;
        if (b == null || args == null || args.length < 4) {
            log("callback 前置条件异常: backup=" + (b != null) + ", argc=" + (args == null ? -1 : args.length));
            return null;
        }
        Object self = args[0];
        Object r;
        try {
            r = b.invoke(self, args[1], args[2], args[3]);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
        if (r != null) {
            log("d(" + args[2] + "," + args[3] + ") 原返回非 null -> " + describe(r));
            return r;
        }
        log("d(" + args[2] + "," + args[3] + ") 返回 null -> 补 f0.c(18,a,b)");
        Throwable last = null;
        for (Constructor<?> c : evtClass.getDeclaredConstructors()) {
            if (c.getParameterCount() != 3) {
                continue;
            }
            try {
                c.setAccessible(true);
                Object ev = c.newInstance(18, args[2], args[3]);
                log("f0.c(18," + args[2] + "," + args[3] + ") 构造成功 -> " + describe(ev));
                return ev;
            } catch (IllegalArgumentException e) {
                // 参数类型不匹配，试下一个 3 参构造
                last = e;
            } catch (InvocationTargetException e) {
                last = e.getCause();
                log("f0.c 构造抛异常: " + last);
            }
        }
        log("f0.c 构造失败：没有可用的 3 参构造" + (last != null ? " (" + last + ")" : ""));
        return null;
    }

    private static String describe(Object o) {
        return o.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(o));
    }
}
