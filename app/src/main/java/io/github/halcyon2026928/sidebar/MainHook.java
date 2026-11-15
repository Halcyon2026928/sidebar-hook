package io.github.halcyon2026928.sidebar;

import org.xmlpull.v1.XmlSerializer;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 解除智能侧边栏最多 20 个应用限制。
 *
 * 20 的硬上限在 EdgePanelFileUtil 里，该类被 R8 混淆成不同短名：
 *   16.14.6 / ColorOS 13：com.oplus.smartsidebar.utils.n
 *   17.9.8：com.oplus.smartsidebar.utils.n
 *   17.11.2：com.oplus.smartsidebar.utils.o
 * 于是改成按“方法签名特征”定位，不再依赖混淆后的类名/方法名。
 *
 * 特征（三版一致，均为 public 方法）：
 *   (FileOutputStream, List, int) -> XmlSerializer   写用户列表 XML（buildUserListXmlSerializer）
 *   (XmlPullParser, List)         -> int             解析 XML，内部有 list.size() < 20 截断
 *   (File, List)                  -> int             从文件读取（readLocalUser）
 *   (FileInputStream, List)       -> int             从流读取，直接转调上面的解析方法
 *
 * 做法：锁定同时具备 (FileInputStream,List) 与 (File,List)/(FileOutputStream,List,int)
 * 的类，然后 hook 流读取方法。流读取方法会把调用方传进来的 List 原样交给解析方法，
 * 因此换成一个 size() 恒为 0 的列表，就能让解析方法里的 size() < 20 永远成立，
 * 超限条目全部读进来，方法返回后再合并回真实列表。
 */
@SuppressWarnings("none")
public class MainHook implements IXposedHookLoadPackage {

    private static final String TARGET_PACKAGE = "com.coloros.smartsidebar";
    private static final String APP_PACKAGE_PREFIX = "com.oplus.smartsidebar";
    private static final String UTILS_PACKAGE = "com.oplus.smartsidebar.utils";

    private static final String USER_PANEL_VIEW =
            "com.oplus.smartsidebar.panelview.edgepanel.mainpanel.UserPanelView";
    private static final String APP_LABEL_DATA =
            "com.oplus.smartsidebar.panelview.edgepanel.data.AppLabelData";
    private static final String VIEW_TYPE =
            "com.oplus.smartsidebar.panelview.data.ViewType";

    /** 已知的历史类名，仅用于“提前触发加载 + 立即挂钩”，真正的判定仍走签名特征。 */
    private static final String[] KNOWN_FILE_UTIL_CLASSES = {
            UTILS_PACKAGE + ".o",
            UTILS_PACKAGE + ".n",
    };

    private static final Set<String> HOOKED_METHOD_KEYS = new HashSet<>();
    private static final ThreadLocal<Boolean> IN_INSPECT = new ThreadLocal<>();

    @Override
    @SuppressWarnings("SpellCheckingInspection")
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!TARGET_PACKAGE.equals(lpparam.packageName)) {
            return;
        }
        XposedBridge.log("[sidebar-hook] loaded: " + lpparam.packageName);
        hookCanAdd(lpparam.classLoader);
        installFileUtilFeatureFinder(lpparam.classLoader);
        hookUpdateEditLabel(lpparam.classLoader);
        hookPerformAdd(lpparam.classLoader);
    }

    // ------------------------------------------------------------------
    // 1. 20 个上限：按签名特征定位 EdgePanelFileUtil
    // ------------------------------------------------------------------

    /**
     * 挂 ClassLoader.loadClass：目标包内每个类加载时检查一次签名，
     * 命中就用同一个特征 hook 读文件方法（类名/方法名换成什么都没关系）。
     */
    private void installFileUtilFeatureFinder(final ClassLoader classLoader) {
        try {
            XposedHelpers.findAndHookMethod(ClassLoader.class, "loadClass", String.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (IN_INSPECT.get() != null) {
                                return;
                            }
                            Object result = param.getResult();
                            if (!(result instanceof Class)) {
                                return;
                            }
                            Class<?> clazz = (Class<?>) result;
                            String name = clazz.getName();
                            if (!name.startsWith(APP_PACKAGE_PREFIX) || !name.contains(".utils")) {
                                return;
                            }
                            inspectFileUtilClass(clazz);
                        }
                    });
            XposedBridge.log("[sidebar-hook] feature finder installed");
        } catch (Throwable t) {
            XposedBridge.log("[sidebar-hook] install feature finder failed: " + t);
        }

        // 快速路径：已知历史类名直接找一遍，避免特征扫描还没触发时错过
        for (String className : KNOWN_FILE_UTIL_CLASSES) {
            try {
                Class<?> clazz = XposedHelpers.findClass(className, classLoader);
                inspectFileUtilClass(clazz);
            } catch (Throwable ignored) {
                // 该类名在当前版本不存在，交给特征扫描
            }
        }
    }

    /**
     * 结构判定 + 挂钩。要求同时具备：
     *   (FileInputStream, List) -> int          流读取
     *   (File, List) -> int 或 (FileOutputStream, List, int) -> XmlSerializer
     * 这三组签名同时出现，基本只有 EdgePanelFileUtil 能满足。
     */
    private void inspectFileUtilClass(Class<?> clazz) {
        IN_INSPECT.set(Boolean.TRUE);
        try {
            Method readStream = findMethod(clazz, "int", FileInputStream.class, List.class);
            if (readStream == null) {
                return;
            }
            Method readFile = findMethod(clazz, "int", File.class, List.class);
            Method buildXml = findMethod(clazz, XmlSerializer.class.getName(),
                    FileOutputStream.class, List.class, int.class);
            if (readFile == null && buildXml == null) {
                return;
            }
            hookReadStream(readStream);
        } catch (Throwable t) {
            XposedBridge.log("[sidebar-hook] inspect " + clazz.getName() + " failed: " + t);
        } finally {
            IN_INSPECT.remove();
        }
    }

    private void hookReadStream(final Method method) {
        String key = method.getDeclaringClass().getName() + "#" + method.getName();
        synchronized (HOOKED_METHOD_KEYS) {
            if (!HOOKED_METHOD_KEYS.add(key)) {
                return;
            }
        }
        try {
            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args.length < 2 || !(param.args[1] instanceof List)) {
                        return;
                    }
                    // 保存真实列表，换成 size() 恒为 0 的收集列表
                    param.setObjectExtra("sidebar_real_list", param.args[1]);
                    param.args[1] = new ArrayList<Object>() {
                        @Override
                        public int size() {
                            return 0;
                        }
                    };
                }

                @Override
                @SuppressWarnings("unchecked")
                protected void afterHookedMethod(MethodHookParam param) {
                    Object real = param.getObjectExtra("sidebar_real_list");
                    Object collected = param.args.length > 1 ? param.args[1] : null;
                    if (real instanceof List && collected instanceof List) {
                        int count = ((List<?>) collected).size();
                        ((List<Object>) real).addAll((List<Object>) collected);
                        if (count > 20) {
                            XposedBridge.log("[sidebar-hook] read " + count
                                    + " entries, bypassed the 20 limit");
                        }
                    }
                }
            });
            XposedBridge.log("[sidebar-hook] feature matched, read hook -> "
                    + method.getDeclaringClass().getName() + "#" + method.getName() + "(...)");
        } catch (Throwable t) {
            synchronized (HOOKED_METHOD_KEYS) {
                HOOKED_METHOD_KEYS.remove(key);
            }
            XposedBridge.log("[sidebar-hook] hook read method failed: " + t);
        }
    }

    /** 按“返回类型 + 参数类型”精确匹配方法，绕开混淆后的方法名。 */
    private static Method findMethod(Class<?> clazz, String returnType, Class<?>... params) {
        try {
            for (Method m : clazz.getDeclaredMethods()) {
                if (!m.getReturnType().getName().equals(returnType)) {
                    continue;
                }
                Class<?>[] actual = m.getParameterTypes();
                if (actual.length != params.length) {
                    continue;
                }
                boolean match = true;
                for (int i = 0; i < params.length; i++) {
                    if (!actual[i].getName().equals(params[i].getName())) {
                        match = false;
                        break;
                    }
                }
                if (match) {
                    return m;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    // ------------------------------------------------------------------
    // 2. 添加入口：解除 canAdd 的 size() < 20 判断
    // ------------------------------------------------------------------

    private void hookCanAdd(ClassLoader classLoader) {
        try {
            XposedHelpers.findAndHookMethod(USER_PANEL_VIEW, classLoader, "canAdd", String.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            boolean animating = (boolean) XposedHelpers.callMethod(
                                    param.thisObject, "isEditAnimating");
                            param.setResult(!animating);
                        }
                    });
            XposedBridge.log("[sidebar-hook] canAdd hooked");
        } catch (Throwable t) {
            XposedBridge.log("[sidebar-hook] hook canAdd failed: " + t);
        }
    }

    // ------------------------------------------------------------------
    // 3. 编辑面板：满 20 没有空位时，新图标追加到末尾而不是覆盖第 0 项
    // ------------------------------------------------------------------

    private void hookUpdateEditLabel(ClassLoader classLoader) {
        try {
            Class<?> appLabelDataClass = XposedHelpers.findClass(APP_LABEL_DATA, classLoader);
            Class<?> viewTypeClass = XposedHelpers.findClass(VIEW_TYPE, classLoader);
            final Object editOccupancy = XposedHelpers.getStaticObjectField(viewTypeClass, "EDIT_OCCUPANCY");

            XposedHelpers.findAndHookMethod(USER_PANEL_VIEW, classLoader,
                    "updateEditLabelAndScroll2LastUserData",
                    int.class, appLabelDataClass, boolean.class,
                    new XC_MethodHook() {
                        @Override
                        @SuppressWarnings("unchecked")
                        protected void beforeHookedMethod(MethodHookParam param) {
                            int index = (int) param.args[0];
                            Object appLabelData = param.args[1];

                            List<Object> panelData = (List<Object>) XposedHelpers.getObjectField(
                                    param.thisObject, "mPanelData");

                            if (panelData.indexOf(appLabelData) >= 0) {
                                return;
                            }

                            boolean hasOccupancy = false;
                            if (index >= 0 && index < panelData.size()) {
                                Object item = panelData.get(index);
                                Object viewType = XposedHelpers.callMethod(item, "getViewType");
                                if (viewType == editOccupancy) {
                                    hasOccupancy = true;
                                }
                            }

                            if (hasOccupancy) {
                                return;
                            }

                            panelData.add(appLabelData);
                            int insertPos = panelData.size() - 1;

                            Object mUserListPanel = XposedHelpers.getObjectField(
                                    param.thisObject, "mUserListPanel");
                            Object mUserList = XposedHelpers.callMethod(mUserListPanel, "getMUserList");
                            Object adapter = XposedHelpers.callMethod(mUserList, "getAdapter");
                            if (adapter != null) {
                                XposedHelpers.callMethod(adapter, "notifyItemInserted", insertPos);
                            }
                            XposedHelpers.callMethod(mUserList, "scrollToPosition", insertPos);

                            param.setResult(null);
                        }
                    });
            XposedBridge.log("[sidebar-hook] updateEditLabel hooked");
        } catch (Throwable t) {
            XposedBridge.log("[sidebar-hook] hook updateEditLabel failed: " + t);
        }
    }

    private void hookPerformAdd(ClassLoader classLoader) {
        try {
            Class<?> appLabelDataClass = XposedHelpers.findClass(APP_LABEL_DATA, classLoader);
            Class<?> viewTypeClass = XposedHelpers.findClass(VIEW_TYPE, classLoader);
            final Object editOccupancy = XposedHelpers.getStaticObjectField(viewTypeClass, "EDIT_OCCUPANCY");

            XposedHelpers.findAndHookMethod(USER_PANEL_VIEW, classLoader, "performAdd",
                    appLabelDataClass,
                    new XC_MethodHook() {
                        @Override
                        @SuppressWarnings("unchecked")
                        protected void afterHookedMethod(MethodHookParam param) {
                            List<Object> panelData = (List<Object>) XposedHelpers.getObjectField(
                                    param.thisObject, "mPanelData");

                            boolean hasOccupancy = false;
                            for (Object item : panelData) {
                                Object viewType = XposedHelpers.callMethod(item, "getViewType");
                                if (viewType == editOccupancy) {
                                    hasOccupancy = true;
                                    break;
                                }
                            }
                            if (hasOccupancy) {
                                return;
                            }

                            Object mUserListPanel = XposedHelpers.getObjectField(
                                    param.thisObject, "mUserListPanel");
                            Object mUserList = XposedHelpers.callMethod(mUserListPanel, "getMUserList");
                            XposedHelpers.callMethod(mUserList, "scrollToPosition", panelData.size());
                        }
                    });
            XposedBridge.log("[sidebar-hook] performAdd hooked");
        } catch (Throwable t) {
            XposedBridge.log("[sidebar-hook] hook performAdd failed: " + t);
        }
    }
}
