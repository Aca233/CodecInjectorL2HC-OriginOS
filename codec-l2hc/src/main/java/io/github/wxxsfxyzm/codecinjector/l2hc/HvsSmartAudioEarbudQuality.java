// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.l2hc;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntConsumer;
import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.matchers.MethodMatcher;

import static io.github.wxxsfxyzm.codecinjector.l2hc.HvsSmartAudioReflect.findMethodDeep;
import static io.github.wxxsfxyzm.codecinjector.l2hc.HvsSmartAudioReflect.single;

/**
 * 通过智慧音频原厂 MBB 命令把“声音质量优先 / 连接质量优先”设置真正下发到耳机。
 * 原厂 SmartHdRepository.Rh -> np.b.d -> q9.b.v().c1(addr, listener, value) 的链路
 * 需要耳机侧收到 QUALITY_FIRST(1) / CONNECT_FIRST(0)；模块只负责下发这一设置，
 * 不改写 L2HC 码率档位、不强制切 AAC、不触发断连重连（极昼D）。
 */
final class HvsSmartAudioEarbudQuality {
    private HvsSmartAudioEarbudQuality() {
    }

    private static volatile Class<?> mbbManagerClass;
    private static volatile Class<?> pairedDevicesClass;

    /** 通过 DexKit 日志字符串锚点解析 MBB / PairedDevicesManager 类，避免固定混淆类名。 */
    static void install(DexKitBridge bridge, ClassLoader loader) {
        try {
            Method managerAnchor = single(bridge, MethodMatcher.create()
                    .usingStrings("cancelLogCollect success = %s")
                    .returnType("void"), loader, "mbb_manager_anchor");
            // 该字符串在内部类 q9.b$g1 的回调里；MBB 管理器是外层类 q9.b，
            // 不能直接把 anchor 的 declaringClass 当成管理器（极昼D）。
            if (managerAnchor != null) mbbManagerClass = outermostEnclosing(managerAnchor.getDeclaringClass());
            Method pairedAnchor = single(bridge, MethodMatcher.create()
                    .usingStrings("refreshPrimaryList -> %s")
                    .returnType("void"), loader, "paired_devices_anchor");
            if (pairedAnchor != null) pairedDevicesClass = outermostEnclosing(pairedAnchor.getDeclaringClass());
            HuaweiSmartAudioBridge.log("stage=smart_audio_quality event=earbud_reflect_lookup"
                    + " manager=" + (mbbManagerClass == null ? "null" : mbbManagerClass.getName())
                    + " paired=" + (pairedDevicesClass == null ? "null" : pairedDevicesClass.getName()));
        } catch (Throwable error) {
            HuaweiSmartAudioBridge.log("stage=smart_audio_quality event=earbud_reflect_lookup_failed error=" + error);
        }
    }

    private static Class<?> outermostEnclosing(Class<?> cls) {
        while (cls != null && cls.getEnclosingClass() != null) cls = cls.getEnclosingClass();
        return cls;
    }

    /**
     * 返回 true 表示已通过原厂服务 g(String, e) 发出（会同步 np.g 缓存和模块状态），
     * false 表示走了直发 MBB 兜底或失败（极昼D）。
     */
    static boolean send(String mac, boolean preferred) {
        String addr = HuaweiSmartAudioBridge.normalizeMac(mac);
        if (addr == null) addr = HuaweiSmartAudioBridge.currentSmartAudioMac();
        if (addr == null) {
            HuaweiSmartAudioBridge.log("stage=smart_audio_quality event=earbud_set_skip"
                    + " reason=no_mac preferred=" + preferred);
            return false;
        }
        if (HvsSmartAudioQualityHooks.setViaSmartHdService(addr, preferred)) return true;
        try {
            ClassLoader loader = HuaweiSmartAudioBridge.appLoader;
            if (loader == null) loader = HvsSmartAudioEarbudQuality.class.getClassLoader();
            Class<?> managerClass = mbbManagerClass;
            if (managerClass == null) {
                HuaweiSmartAudioBridge.log("stage=smart_audio_quality event=earbud_set_failed"
                        + " reason=no_mbb_manager");
                return false;
            }
            Method v = findSingletonMethod(managerClass);
            if (v == null) {
                HuaweiSmartAudioBridge.log("stage=smart_audio_quality event=earbud_set_failed"
                        + " reason=no_singleton");
                return false;
            }
            v.setAccessible(true);
            Object manager = v.invoke(null);
            if (manager == null) {
                HuaweiSmartAudioBridge.log("stage=smart_audio_quality event=earbud_set_failed"
                        + " reason=null_manager");
                return false;
            }
            Class<?> listenerClass = resolveListenerClass(loader);
            Object listener = Proxy.newProxyInstance(loader, new Class<?>[]{listenerClass},
                    (proxy, method, args) -> {
                        if ("toString".equals(method.getName())) {
                            return "CodecInjectorSmartHdRsp";
                        }
                        if ("hashCode".equals(method.getName())) {
                            return System.identityHashCode(proxy);
                        }
                        if ("equals".equals(method.getName())) {
                            return proxy == (args != null && args.length > 0 ? args[0] : null);
                        }
                        HuaweiSmartAudioBridge.log("stage=smart_audio_quality event=earbud_set_rsp"
                                + " method=" + method.getName()
                                + " argc=" + (args == null ? 0 : args.length));
                        return null;
                    });
            Method c1 = resolveVoidMethod(managerClass, "c1",
                    String.class, listenerClass, int.class);
            if (c1 == null) {
                HuaweiSmartAudioBridge.log("stage=smart_audio_quality event=earbud_set_failed"
                        + " reason=no_set_method");
                return false;
            }
            c1.setAccessible(true);
            int value = preferred ? 1 : 0;
            c1.invoke(manager, addr, listener, value);
            HuaweiSmartAudioBridge.log("stage=smart_audio_quality event=earbud_set_sent"
                    + " preferred=" + preferred + " value=" + value + " addr=" + addr
                    + " via=SmartHdMbb");
            return true;
        } catch (Throwable error) {
            HuaweiSmartAudioBridge.log("stage=smart_audio_quality event=earbud_set_failed"
                    + " preferred=" + preferred + " addr=" + addr + " error=" + error);
            return false;
        }
    }

    private static final Map<String, Long> lastEnsureDualAt = new ConcurrentHashMap<>();
    private static final Map<String, Boolean> dualEnsureInFlight = new ConcurrentHashMap<>();
    private static final int DUAL_QUERY_ATTEMPTS = 2;
    private static final long DUAL_QUERY_TIMEOUT_MS = 3000L;

    /**
     * HVS 开启会自动切到声音质量优先；若此时原厂“音频连接自动切换/多设备连接”仍为开，
     * 通过原厂 MbbCmd 查询并关闭，保持与原厂质量优先互斥一致（极昼D）。
     * 同一设备查询防重入，单次查询 3 秒超时并重试一次，避免 MBB 偶发慢回包时过早关闭双连接。
     */
    static void ensureDualConnectOff(String mac, String reason) {
        String addr = HuaweiSmartAudioBridge.normalizeMac(mac);
        if (addr == null) addr = HuaweiSmartAudioBridge.currentSmartAudioMac();
        if (addr == null) return;
        long now = SystemClock.elapsedRealtime();
        Long prev = lastEnsureDualAt.put(addr, now);
        if (prev != null && now - prev < 1500L) return;
        if (dualEnsureInFlight.putIfAbsent(addr, Boolean.TRUE) != null) {
            HuaweiSmartAudioBridge.log("stage=smart_audio_quality event=dual_ensure_skip"
                    + " reason=in_flight addr=" + addr);
            return;
        }
        final String target = addr;
        HuaweiSmartAudioBridge.log("stage=smart_audio_quality event=dual_ensure_start"
                + " reason=" + reason + " addr=" + target);
        queryDualWithRetry(target, reason, 1);
    }

    private static void queryDualWithRetry(final String addr, final String reason, final int attempt) {
        final Handler handler = new Handler(Looper.getMainLooper());
        final AtomicBoolean settled = new AtomicBoolean(false);
        final Runnable timeout = () -> {
            if (!settled.compareAndSet(false, true)) return;
            if (attempt < DUAL_QUERY_ATTEMPTS) {
                HuaweiSmartAudioBridge.log("stage=smart_audio_quality event=dual_ensure_timeout_retry"
                        + " reason=" + reason + " addr=" + addr + " attempt=" + attempt);
                queryDualWithRetry(addr, reason, attempt + 1);
                return;
            }
            dualEnsureInFlight.remove(addr);
            HuaweiSmartAudioBridge.log("stage=smart_audio_quality event=dual_ensure_timeout"
                    + " reason=" + reason + " addr=" + addr + " attempts=" + attempt);
            disableDualConnect(addr, reason + "_timeout");
        };
        handler.postDelayed(timeout, DUAL_QUERY_TIMEOUT_MS);
        queryDoubleConnect(addr, status -> {
            if (!settled.compareAndSet(false, true)) return;
            handler.removeCallbacks(timeout);
            HuaweiSmartAudioBridge.log("stage=smart_audio_quality event=dual_ensure_status"
                    + " status=" + status + " attempt=" + attempt
                    + " reason=" + reason + " addr=" + addr);
            if (status == 1) {
                dualEnsureInFlight.remove(addr);
                disableDualConnect(addr, reason);
            } else if (status < 0) {
                if (attempt < DUAL_QUERY_ATTEMPTS) {
                    queryDualWithRetry(addr, reason, attempt + 1);
                } else {
                    dualEnsureInFlight.remove(addr);
                    disableDualConnect(addr, reason + "_query_failed");
                }
            } else {
                dualEnsureInFlight.remove(addr);
            }
        });
    }

    private static void queryDoubleConnect(String mac, IntConsumer callback) {
        try {
            ClassLoader loader = HuaweiSmartAudioBridge.appLoader;
            if (loader == null) loader = HvsSmartAudioEarbudQuality.class.getClassLoader();
            Class<?> managerClass = mbbManagerClass;
            if (managerClass == null) {
                postMain(() -> callback.accept(-1));
                return;
            }
            Method v = findSingletonMethod(managerClass);
            if (v == null) {
                postMain(() -> callback.accept(-1));
                return;
            }
            v.setAccessible(true);
            Object manager = v.invoke(null);
            if (manager == null) {
                postMain(() -> callback.accept(-1));
                return;
            }
            Class<?> listenerClass = resolveListenerClass(loader);
            Object listener = Proxy.newProxyInstance(loader, new Class<?>[]{listenerClass},
                    (proxy, method, args) -> {
                        String name = method.getName();
                        if ("toString".equals(name)) return "CodecInjectorDualQuery";
                        if ("hashCode".equals(name)) return System.identityHashCode(proxy);
                        if ("equals".equals(name)) {
                            return proxy == (args != null && args.length > 0 ? args[0] : null);
                        }
                        int parsed = -1;
                        if ("onSuccess".equals(name) && args != null) {
                            for (Object arg : args) {
                                int status = readStatus(arg);
                                if (status >= 0) {
                                    parsed = status;
                                    break;
                                }
                            }
                        }
                        int value = parsed;
                        postMain(() -> callback.accept(value));
                        return null;
                    });
            Method u0 = resolveVoidMethod(manager.getClass(), "u0", String.class, listenerClass);
            if (u0 == null) {
                postMain(() -> callback.accept(-1));
                return;
            }
            u0.setAccessible(true);
            u0.invoke(manager, mac, listener);
        } catch (Throwable error) {
            HuaweiSmartAudioBridge.log("stage=smart_audio_quality event=dual_ensure_query_failed"
                    + " addr=" + mac + " error=" + error);
            postMain(() -> callback.accept(-1));
        }
    }

    private static int readStatus(Object bean) {
        if (bean == null) return -1;
        for (String name : new String[]{"b", "getStatus", "getState"}) {
            try {
                Method m = findMethodDeep(bean.getClass(), name);
                if (m == null) continue;
                m.setAccessible(true);
                Object v = m.invoke(bean);
                if (v instanceof Number) return ((Number) v).intValue();
            } catch (Throwable ignored) {
            }
        }
        return -1;
    }

    private static void disableDualConnect(String mac, String reason) {
        try {
            ClassLoader loader = HuaweiSmartAudioBridge.appLoader;
            if (loader == null) loader = HvsSmartAudioEarbudQuality.class.getClassLoader();
            Class<?> managerClass = mbbManagerClass;
            if (managerClass == null) return;
            Method v = findSingletonMethod(managerClass);
            if (v == null) return;
            v.setAccessible(true);
            Object manager = v.invoke(null);
            if (manager == null) return;
            Class<?> listenerClass = resolveListenerClass(loader);
            Object listener = Proxy.newProxyInstance(loader, new Class<?>[]{listenerClass},
                    (proxy, method, args) -> {
                        String name = method.getName();
                        if ("toString".equals(name)) return "CodecInjectorDualDisable";
                        if ("hashCode".equals(name)) return System.identityHashCode(proxy);
                        if ("equals".equals(name)) {
                            return proxy == (args != null && args.length > 0 ? args[0] : null);
                        }
                        HuaweiSmartAudioBridge.log("stage=smart_audio_quality event=dual_disable_rsp"
                                + " method=" + name + " reason=" + reason + " addr=" + mac);
                        if ("onSuccess".equals(name)) {
                            updateDualConnectCache(mac, false);
                            postMain(() -> {
                                HvsSmartAudioQualityHooks.refreshDualConnectCard(false);
                                HvsSmartAudioUiHooks.refreshUi();
                            });
                        }
                        return null;
                    });
            Method y0 = resolveVoidMethod(manager.getClass(), "Y0",
                    String.class, listenerClass, boolean.class);
            if (y0 == null) return;
            y0.setAccessible(true);
            y0.invoke(manager, mac, listener, false);
            HuaweiSmartAudioBridge.log("stage=smart_audio_quality event=dual_disable_sent"
                    + " reason=" + reason + " addr=" + mac);
        } catch (Throwable error) {
            HuaweiSmartAudioBridge.log("stage=smart_audio_quality event=dual_disable_failed"
                    + " addr=" + mac + " error=" + error);
        }
    }

    private static void updateDualConnectCache(String mac, boolean enabled) {
        try {
            Class<?> holderClass = pairedDevicesClass;
            if (holderClass == null) return;
            Method w = resolveStaticStringHolder(holderClass);
            if (w == null) return;
            w.setAccessible(true);
            Object holder = w.invoke(null, mac);
            if (holder == null) return;
            Method e0 = resolveVoidMethod(holder.getClass(), "e0", boolean.class);
            if (e0 == null) return;
            e0.setAccessible(true);
            e0.invoke(holder, enabled);
        } catch (Throwable ignored) {
        }
    }

    private static Class<?> resolveListenerClass(ClassLoader loader) throws Exception {
        return Class.forName(
                "com.huawei.audiodevicekit.audiobluetooth.layer.data.entity.IRspListener",
                false, loader);
    }

    private static void postMain(Runnable action) {
        if (action == null) return;
        try {
            new Handler(Looper.getMainLooper()).post(action);
        } catch (Throwable error) {
            action.run();
        }
    }
    private static Method findStaticNoArg(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try {
                Method method = c.getDeclaredMethod(name);
                if (Modifier.isStatic(method.getModifiers())) return method;
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }

    private static Method findSingletonMethod(Class<?> managerClass) {
        Method named = findStaticNoArg(managerClass, "v");
        if (named != null) return named;
        List<Method> matches = new ArrayList<>();
        for (Class<?> c = managerClass; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (!Modifier.isStatic(m.getModifiers())) continue;
                if (m.getParameterTypes().length != 0) continue;
                if (!managerClass.isAssignableFrom(m.getReturnType())) continue;
                matches.add(m);
            }
        }
        return matches.size() == 1 ? matches.get(0) : null;
    }

    private static Method resolveVoidMethod(Class<?> cls, String name, Class<?>... params) {
        Method named = findMethodDeep(cls, name, params);
        if (named != null && named.getReturnType() == void.class) return named;
        List<Method> matches = new ArrayList<>();
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getReturnType() != void.class) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length != params.length) continue;
                boolean same = true;
                for (int i = 0; i < ps.length; i++) {
                    if (ps[i] != params[i]) { same = false; break; }
                }
                if (same) matches.add(m);
            }
        }
        if (matches.size() == 1) return matches.get(0);
        HuaweiSmartAudioBridge.log("stage=smart_audio_quality event=method_resolve_failed"
                + " class=" + cls.getName() + " name=" + name + " matches=" + matches.size());
        return null;
    }

    private static Method resolveStaticStringHolder(Class<?> holderClass) {
        Method named = findMethodDeep(holderClass, "w", String.class);
        if (named != null && Modifier.isStatic(named.getModifiers())
                && holderClass.isAssignableFrom(named.getReturnType())) {
            return named;
        }
        List<Method> matches = new ArrayList<>();
        for (Class<?> c = holderClass; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (!Modifier.isStatic(m.getModifiers())) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length == 1 && ps[0] == String.class
                        && holderClass.isAssignableFrom(m.getReturnType())) {
                    matches.add(m);
                }
            }
        }
        return matches.size() == 1 ? matches.get(0) : null;
    }
}