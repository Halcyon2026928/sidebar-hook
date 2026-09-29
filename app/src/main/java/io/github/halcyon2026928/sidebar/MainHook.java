package io.github.halcyon2026928.sidebar;

import org.xmlpull.v1.XmlPullParser;

import java.util.ArrayList;
import java.util.List;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

@SuppressWarnings("none")
public class MainHook implements IXposedHookLoadPackage {

    private static final String TARGET_PACKAGE = "com.coloros.smartsidebar";
    private static final String USER_PANEL_VIEW =
            "com.oplus.smartsidebar.panelview.edgepanel.mainpanel.UserPanelView";
    private static final String EDGE_PANEL_FILE_UTIL =
            "com.oplus.smartsidebar.utils.n";
    private static final String APP_LABEL_DATA =
            "com.oplus.smartsidebar.panelview.edgepanel.data.AppLabelData";
    private static final String VIEW_TYPE =
            "com.oplus.smartsidebar.panelview.data.ViewType";

    @Override
    @SuppressWarnings("SpellCheckingInspection")
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!TARGET_PACKAGE.equals(lpparam.packageName)) {
            return;
        }
        XposedBridge.log("[sidebar-hook] loaded: " + lpparam.packageName);
        hookCanAdd(lpparam.classLoader);
        hookReadUserBeans(lpparam.classLoader);
        hookUpdateEditLabel(lpparam.classLoader);
        hookPerformAdd(lpparam.classLoader);
    }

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

    /**
     * 旧版（GT8 / ColorOS 13）：n.u(XmlPullParser, List)
     * 新版（ColorOS 17）：读取方法改为 n.t(XmlPullParser, List)，内部有 list.size() < 20 限制
     * 两个签名都尝试 hook，哪个存在就用哪个。
     */
    private void hookReadUserBeans(ClassLoader classLoader) {
        hookReadMethod(classLoader, "u");
        hookReadMethod(classLoader, "t");
    }

    private void hookReadMethod(ClassLoader classLoader, final String methodName) {
        try {
            XposedHelpers.findAndHookMethod(EDGE_PANEL_FILE_UTIL, classLoader, methodName,
                    XmlPullParser.class, List.class,
                    new XC_MethodHook() {
                        private List<?> originalList;
                        private ArrayList<Object> fakeList;

                        @Override
                        @SuppressWarnings("unchecked")
                        protected void beforeHookedMethod(MethodHookParam param) {
                            originalList = (List<?>) param.args[1];
                            fakeList = new ArrayList<Object>() {
                                @Override
                                public int size() {
                                    return 0;
                                }
                            };
                            param.args[1] = fakeList;
                        }

                        @Override
                        @SuppressWarnings("unchecked")
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (fakeList != null && originalList != null) {
                                ((List<Object>) originalList).addAll(fakeList);
                            }
                            originalList = null;
                            fakeList = null;
                        }
                    });
            XposedBridge.log("[sidebar-hook] readUserBeans hooked: n." + methodName);
        } catch (Throwable t) {
            XposedBridge.log("[sidebar-hook] hook n." + methodName + " not available: " + t);
        }
    }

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
                            int i10 = (int) param.args[0];
                            Object appLabelData = param.args[1];

                            List<Object> panelData = (List<Object>) XposedHelpers.getObjectField(
                                    param.thisObject, "mPanelData");

                            if (panelData.indexOf(appLabelData) >= 0) {
                                return;
                            }

                            boolean hasOccupancy = false;
                            if (i10 >= 0 && i10 < panelData.size()) {
                                Object item = panelData.get(i10);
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
