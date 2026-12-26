// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.l2hc;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.FindMethod;
import org.luckypray.dexkit.query.matchers.MethodMatcher;
import org.luckypray.dexkit.result.MethodData;
import org.luckypray.dexkit.result.MethodDataList;
import static io.github.wxxsfxyzm.codecinjector.l2hc.HuaweiSmartAudioBridge.*;

/**
 * 华为智慧音频 hook 的反射与 DexKit 跨版本符号解析辅助（HVS-Q2 拆出，极昼D）。
 */
final class HvsSmartAudioReflect {
    private HvsSmartAudioReflect() {
    }

    // ---------------- 反射 / DexKit 辅助 ----------------

    static Method single(DexKitBridge bridge, MethodMatcher matcher, ClassLoader loader,
                                 String what) {
        try {
            MethodDataList found = bridge.findMethod(FindMethod.create().matcher(matcher));
            if (found == null || found.size() != 1) {
                log("stage=smart_audio event=lookup_failed target=" + what
                        + " matches=" + (found == null ? -1 : found.size()));
                return null;
            }
            MethodData data = found.get(0);
            try {
                return data.getMethodInstance(loader);
            } catch (NoSuchMethodException error) {
                log("stage=smart_audio event=resolve_failed target=" + what);
                return null;
            }
        } catch (Throwable error) {
            log("stage=smart_audio event=lookup_error target=" + what + " error=" + error);
            return null;
        }
    }

    static String describe(Method method) {
        return method == null ? "null" : method.getDeclaringClass().getName() + "." + method.getName();
    }

    static void invokeBooleanCallback(Object callback, boolean value) {
        if (callback == null) return;
        try {
            Method method = findBooleanVoidMethod(callback.getClass());
            if (method == null) {
                log("stage=smart_audio_spatial event=callback_not_found class="
                        + callback.getClass().getName());
                return;
            }
            method.setAccessible(true);
            method.invoke(callback, value);
        } catch (Throwable error) {
            log("stage=smart_audio_spatial event=callback_failed error=" + error);
        }
    }

    private static Method findBooleanVoidMethod(Class<?> cls) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            List<Method> matches = new ArrayList<>();
            for (Method method : c.getDeclaredMethods()) {
                Class<?>[] ps = method.getParameterTypes();
                if (ps.length == 1 && ps[0] == boolean.class
                        && method.getReturnType() == void.class) {
                    matches.add(method);
                }
            }
            if (matches.size() == 1) return matches.get(0);
            if (matches.size() > 1) {
                log("stage=smart_audio_spatial event=callback_ambiguous class="
                        + c.getName() + " matches=" + matches.size());
                return null;
            }
        }
        for (Class<?> itf : cls.getInterfaces()) {
            Method method = findBooleanVoidMethod(itf);
            if (method != null) return method;
        }
        return null;
    }

    static int intFromModeArg(Object arg) {
        if (arg == null) return -1;
        try {
            Method getMode = findMethodDeep(arg.getClass(), "getMode");
            if (getMode != null) {
                getMode.setAccessible(true);
                Object value = getMode.invoke(arg);
                if (value instanceof Integer) return (Integer) value;
            }
            // 不按 Enum.ordinal() 兜底：房间枚举的 ordinal（1..4）与 mode（0..3）差一，
            // 缺 getMode() 时必须 fail-closed，避免把房间模式映射错位（极昼D）。
            return -1;
        } catch (Throwable error) {
            log("stage=smart_audio_spatial event=mode_arg_failed error=" + error);
        }
        return -1;
    }

    static Method findMethodDeep(Class<?> cls, String name, Class<?>... params) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                return c.getDeclaredMethod(name, params);
            } catch (NoSuchMethodException ignored) {
                // continue up
            }
        }
        return null;
    }

    static Method findMethodByParams(Class<?> cls, Class<?> returnType, Class<?>... params) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            List<Method> matches = new ArrayList<>();
            for (Method method : c.getDeclaredMethods()) {
                if (method.getReturnType() != returnType) continue;
                Class<?>[] ps = method.getParameterTypes();
                if (ps.length != params.length) continue;
                boolean match = true;
                for (int i = 0; i < ps.length; i++) {
                    if (ps[i] != params[i]) { match = false; break; }
                }
                if (match) matches.add(method);
            }
            if (matches.size() == 1) return matches.get(0);
            if (matches.size() > 1) {
                log("stage=smart_audio event=reflect_ambiguous class=" + c.getName()
                        + " return=" + returnType.getSimpleName() + " matches=" + matches.size());
                return null;
            }
        }
        return null;
    }
}
