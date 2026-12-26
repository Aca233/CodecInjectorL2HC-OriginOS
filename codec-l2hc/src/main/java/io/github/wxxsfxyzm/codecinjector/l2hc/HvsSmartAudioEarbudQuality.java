// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.l2hc;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntConsumer;

import static io.github.wxxsfxyzm.codecinjector.l2hc.HvsSmartAudioReflect.findMethodDeep;

/**
 * 通过智慧音频原厂 MBB 命令把“声音质量优先 / 连接质量优先”设置真正下发到耳机。
 * 原厂 SmartHdRepository.Rh -> np.b.d -> q9.b.v().c1(addr, listener, value) 的链路
 * 需要耳机侧收到 QUALITY_FIRST(1) / CONNECT_FIRST(0)；模块只负责下发这一设置，
 * 不改写 L2HC 码率档位、不强制切 AAC、不触发断连重连（极昼D）。
 */
final class HvsSmartAudioEarbudQuality {
    private HvsSmartAudioEarbudQuality() {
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
            Class<?> managerClass = Class.forName("q9.b", false, loader);
            Method v = findStaticNoArg(managerClass, "v");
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
            Class<?> listenerClass = Class.forName(
                    "com.huawei.audiodevicekit.audiobluetooth.layer.data.entity.IRspListener",
                    false, loader);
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
            Method c1 = managerClass.getDeclaredMethod(
                    "c1", String.class, listenerClass, int.class);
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

    /**
     * HVS 开启会自动切到声音质量优先；若此时原厂“音频连接自动切换/多设备连接”仍为开，
     * 通过原厂 q9.b.v().u0 查询并 Y0(false) 关闭，保持与原厂质量优先互斥一致（极昼D）。
     */
    static void ensureDualConnectOff(String mac, String reason) {
        String addr = HuaweiSmartAudioBridge.normalizeMac(mac);
        if (addr == null) addr = HuaweiSmartAudioBridge.currentSmartAudioMac();
        if (addr == null) return;
        long now = SystemClock.elapsedRealtime();
        Long prev = lastEnsureDualAt.put(addr, now);
        if (prev != null && now - prev < 1500L) return;
        final String target = addr;
        HuaweiSmartAudioBridge.log("stage=smart_audio_quality event=dual_ensure_start"
                + " reason=" + reason + " addr=" + target);
        final AtomicBoolean settled = new AtomicBoolean(false);
        final Handler handler = new Handler(Looper.getMainLooper());
        final Runnable timeout = () -> {
            if (!settled.compareAndSet(false, true)) return;
            HuaweiSmartAudioBridge.log("stage=smart_audio_quality event=dual_ensure_timeout"
                    + " reason=" + reason + " addr=" + target);
            // 查询无回调时按失败处理，与原厂互斥要求保持一致，避免多设备连接一直保持开启。
            disableDualConnect(target, reason + "_timeout");
        };
        handler.postDelayed(timeout, 2000L);
        queryDoubleConnect(target, status -> {
            if (!settled.compareAndSet(false, true)) return;
            handler.removeCallbacks(timeout);
            HuaweiSmartAudioBridge.log("stage=smart_audio_quality event=dual_ensure_status"
                    + " status=" + status + " reason=" + reason + " addr=" + target);
            if (status == 1 || status < 0) {
                disableDualConnect(target, reason);
            }
        });
    }

    private static void queryDoubleConnect(String mac, IntConsumer callback) {
        try {
            ClassLoader loader = HuaweiSmartAudioBridge.appLoader;
            if (loader == null) loader = HvsSmartAudioEarbudQuality.class.getClassLoader();
            Class<?> managerClass = Class.forName("q9.b", false, loader);
            Method v = findStaticNoArg(managerClass, "v");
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
            Method u0 = findMethodDeep(manager.getClass(), "u0", String.class, listenerClass);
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
            Class<?> managerClass = Class.forName("q9.b", false, loader);
            Method v = findStaticNoArg(managerClass, "v");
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
            Method y0 = findMethodDeep(manager.getClass(), "Y0",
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
            ClassLoader loader = HuaweiSmartAudioBridge.appLoader;
            if (loader == null) loader = HvsSmartAudioEarbudQuality.class.getClassLoader();
            Class<?> holderClass = Class.forName("lg.k", false, loader);
            Method w = findMethodDeep(holderClass, "w", String.class);
            if (w == null) return;
            w.setAccessible(true);
            Object holder = w.invoke(null, mac);
            if (holder == null) return;
            Method e0 = findMethodDeep(holder.getClass(), "e0", boolean.class);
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
}