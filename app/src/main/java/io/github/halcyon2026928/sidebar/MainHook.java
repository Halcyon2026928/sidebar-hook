package io.github.halcyon2026928.sidebar;

import android.util.Log;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlSerializer;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * 解除智能侧边栏最多 20 个应用限制（libxposed API 102）。
 *
 * 20 的硬上限在 EdgePanelFileUtil 的 XML 解析方法里，该类/方法会被 R8 混淆：
 *   16.14.6 / ColorOS 13：com.oplus.smartsidebar.utils.n#u(XmlPullParser, List)
 *   17.9.8：            com.oplus.smartsidebar.utils.n#t(XmlPullParser, List)
 *   17.11.2：           com.oplus.smartsidebar.utils.o#t(XmlPullParser, List)
 *   17.13.0：           com.oplus.smartsidebar.utils.EdgePanelFileUtil#i(XmlPullParser, ArrayList)
 * 所以按“方法签名特征”定位，不依赖混淆后的类名/方法名；
 * 17.13.0 起参数类型由 List 变成具体 ArrayList，比对时按“任意 Collection 实现”放宽。
 *
 * 两条特征通道（先强后弱，任一命中即挂钩）：
 *   A 流读取通道：(FileInputStream, Collection)->int
 *      且同族还有 (File, Collection)->int 或 (FileOutputStream, Collection, int)->XmlSerializer
 *      命中就 hook 流读取方法——它把调用方的列表原样交给解析方法。
 *   B 解析通道（新增）：(XmlPullParser, Collection)->int
 *      且同族还有写 XML / 读文件的方法，证明这是持久化工具类。
 *      用于未来版本删掉流读取层、或类移出 utils 包时仍能定位。
 * 两条通道同时挂（A 挂流读取，B 挂解析），嵌套调用时逐层替换再逐层合并，
 * 真实列表拿到的条目和顺序都不变，等于给两个入口都上了保险。
 * 做法一致：把传入的列表换成 size() 恒为 0 的收集列表，
 * 让解析方法里的 size() < 20 永远成立，返回后再把内容合并回真实列表。
 *
 * 扫描范围：com.oplus.smartsidebar 全包。
 *   - utils 包内所有类都检查（历史版本都在这里）；
 *   - 其他包里只检查“短名类”（类名末段 <= 4，混淆产物通常是 n/o/a1 这种），
 *     避免全量反射拖慢侧边栏启动。
 *
 * 另外两处（17.13.0）：
 *   UserPanelView#c(String) 是 canAdd：o0.size() < 20 && !V()，只去掉数量判断，
 *   忙碌判据 V()（旧版叫 isEditAnimating()）照旧保留。
 *   UserPanelView#d(AppLabelData) 添加后靠 p0 里 EDIT_OCCUPANCY 占位的下标决定插入位置，
 *   满 20 后没有占位，indexOf 返回 -1 被 Math.max 拉成 0，顶部图标就被顶掉；
 *   因此在原方法执行前若 p0 里没有占位，就先在末尾补一个 n0。
 */
@SuppressWarnings("none")
public final class MainHook extends XposedModule {

    private static final String TAG = "sidebar-hook";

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
            UTILS_PACKAGE + ".EdgePanelFileUtil", // 17.13.0 起未混淆
            UTILS_PACKAGE + ".o",                 // 17.11.2
            UTILS_PACKAGE + ".n",                 // 16.14.6 / 17.9.8
    };

    /** canAdd 候选方法名：17.11.2 及更早为 canAdd，17.13.0 混淆成 c。 */
    private static final String[] CAN_ADD_NAMES = {"canAdd", "c"};

    /** 判断面板是否处于动画/忙碌状态：17.13.0 为 V()，更早为 isEditAnimating()。 */
    private static final String[] BUSY_NAMES = {"V", "isEditAnimating"};

    /** 添加应用后摆放图标的方法：17.13.0 为 d(AppLabelData)，更早为 performAdd。 */
    private static final String[] ADD_NAMES = {"d", "performAdd"};

    private static final Set<String> HOOKED_METHOD_KEYS = new HashSet<>();
    private static final ThreadLocal<Boolean> IN_INSPECT = new ThreadLocal<>();

    private volatile boolean mHooksInstalled;

    // ------------------------------------------------------------------
    // 框架回调
    // ------------------------------------------------------------------

    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        log(Log.INFO, TAG, "module loaded: process=" + param.getProcessName()
                + ", api=" + getApiVersion() + ", framework=" + getFrameworkName()
                + " " + getFrameworkVersion());
    }

    @Override
    public void onPackageLoaded(XposedModuleInterface.PackageLoadedParam param) {
        if (!TARGET_PACKAGE.equals(param.getPackageName())) {
            return;
        }
        synchronized (this) {
            if (mHooksInstalled) {
                return;
            }
            mHooksInstalled = true;
        }
        ClassLoader classLoader = param.getDefaultClassLoader();
        log(Log.INFO, TAG, "target loaded: " + param.getPackageName()
                + ", first=" + param.isFirstPackage());
        hookCanAdd(classLoader);
        installFileUtilFeatureFinder(classLoader);
        if (!hookAddToEnd(classLoader)) {
            // 老版本没有 d(AppLabelData)，退回原来的 mPanelData 两条 hook
            hookUpdateEditLabel(classLoader);
            hookPerformAdd(classLoader);
        }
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
            Method loadClass = ClassLoader.class.getDeclaredMethod("loadClass", String.class);
            hook(loadClass).intercept(chain -> {
                Object result = chain.proceed();
                if (IN_INSPECT.get() != null || !(result instanceof Class)) {
                    return result;
                }
                Class<?> clazz = (Class<?>) result;
                String name = clazz.getName();
                if (shouldInspectClass(name)) {
                    inspectFileUtilClass(clazz);
                }
                return result;
            });
            log(Log.INFO, TAG, "feature finder installed");
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "install feature finder failed", t);
        }

        // 快速路径：已知历史类名直接找一遍，避免特征扫描还没触发时错过
        for (String className : KNOWN_FILE_UTIL_CLASSES) {
            Class<?> clazz = findClassIfExists(className, classLoader);
            if (clazz != null) {
                inspectFileUtilClass(clazz);
            }
        }
    }

    /**
     * 结构判定 + 挂钩。
     * A 通道要求同时具备：
     *   (FileInputStream, Collection) -> int          流读取
     *   (File, Collection) -> int 或 (FileOutputStream, Collection, int) -> XmlSerializer
     * B 通道要求同时具备：
     *   (XmlPullParser, Collection) -> int            解析 XML，内部有 size() < 20 截断
     *   (File/FileInputStream, Collection) -> int 或 (FileOutputStream, Collection, int) -> XmlSerializer
     * 这几组签名同时出现，基本只有 EdgePanelFileUtil 能满足。
     */
    private void inspectFileUtilClass(Class<?> clazz) {
        IN_INSPECT.set(Boolean.TRUE);
        try {
            Method readStream = findMethod(clazz, "int", FileInputStream.class, Collection.class);
            Method readFile = findMethod(clazz, "int", File.class, Collection.class);
            Method buildXml = findMethod(clazz, XmlSerializer.class.getName(),
                    FileOutputStream.class, Collection.class, int.class);
            Method parseXml = findMethod(clazz, "int", XmlPullParser.class, Collection.class);

            boolean isFileContainer = readFile != null || buildXml != null;
            if (isFileContainer && readStream != null) {
                // A 通道：流读取入口
                hookReadStream(readStream);
            }
            if (isFileContainer && parseXml != null) {
                // B 通道：解析入口，和 A 同时挂也不冲突——
                // 外层把真实列表换成零尺寸列表，内层再换一次，返回后逐层合并回去
                hookParse(parseXml);
            }
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "inspect " + clazz.getName() + " failed", t);
        } finally {
            IN_INSPECT.remove();
        }
    }

    /** utils 包全扫；其他包只扫混淆短名类，控制启动开销。 */
    private static boolean shouldInspectClass(String name) {
        if (!name.startsWith(APP_PACKAGE_PREFIX)) {
            return false;
        }
        if (name.contains(".utils")) {
            return true;
        }
        int dot = name.lastIndexOf('.');
        return dot > 0 && name.length() - dot - 1 <= 4;
    }

    /**
     * size() 恒为 0 的收集列表：骗过解析方法里的 size() < 20 判断。
     * realCount 记录真正收进来的条目数，供日志使用（size() 已被改写）。
     * addAll 逐条 add，这样嵌套一层 ZeroSizeList 时计数也不会丢。
     */
    private static final class ZeroSizeList extends ArrayList<Object> {
        int realCount;

        @Override
        public int size() {
            return 0;
        }

        @Override
        public boolean add(Object o) {
            realCount++;
            return super.add(o);
        }

        @Override
        public boolean addAll(Collection<?> c) {
            boolean changed = false;
            for (Object o : c) {
                changed |= add(o);
            }
            return changed;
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
            hook(method).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        List<Object> args = new ArrayList<>(chain.getArgs());
                        if (args.size() < 2 || !(args.get(1) instanceof Collection)) {
                            return chain.proceed();
                        }
                        // 保存真实列表，换成 size() 恒为 0 的收集列表
                        @SuppressWarnings("unchecked")
                        Collection<Object> real = (Collection<Object>) args.get(1);
                        ZeroSizeList collector = new ZeroSizeList();
                        Object[] newArgs = args.toArray(new Object[0]);
                        newArgs[1] = collector;
                        Object result = chain.proceed(newArgs);
                        int count = collector.realCount;
                        real.addAll(collector);
                        if (count > 20) {
                            log(Log.INFO, TAG, "read " + count
                                    + " entries, bypassed the 20 limit");
                        }
                        return result;
                    });
            log(Log.INFO, TAG, "feature matched, read hook -> "
                    + method.getDeclaringClass().getName() + "#" + method.getName() + "(...)");
        } catch (Throwable t) {
            synchronized (HOOKED_METHOD_KEYS) {
                HOOKED_METHOD_KEYS.remove(key);
            }
            log(Log.ERROR, TAG, "hook read method failed", t);
        }
    }

    /**
     * B 通道：直接接管 (XmlPullParser, Collection) -> int 解析方法。
     * 与 A 通道同时安装：外层流读取把真实列表换成零尺寸列表交给解析方法，
     * 这里再换一次，返回后依次合并，条目只加一次。
     */
    private void hookParse(final Method method) {
        String key = method.getDeclaringClass().getName() + "#" + method.getName();
        synchronized (HOOKED_METHOD_KEYS) {
            if (!HOOKED_METHOD_KEYS.add(key)) {
                return;
            }
        }
        try {
            hook(method).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        List<Object> args = new ArrayList<>(chain.getArgs());
                        if (args.size() < 2 || !(args.get(1) instanceof Collection)) {
                            return chain.proceed();
                        }
                        @SuppressWarnings("unchecked")
                        Collection<Object> real = (Collection<Object>) args.get(1);
                        ZeroSizeList collector = new ZeroSizeList();
                        Object[] newArgs = args.toArray(new Object[0]);
                        newArgs[1] = collector;
                        Object result = chain.proceed(newArgs);
                        int count = collector.realCount;
                        real.addAll(collector);
                        if (count > 0) {
                            log(Log.INFO, TAG, "parsed " + count
                                    + " entries, bypassed the 20 limit");
                        }
                        return result;
                    });
            log(Log.INFO, TAG, "feature matched, parse hook -> "
                    + method.getDeclaringClass().getName() + "#" + method.getName() + "(XmlPullParser, ...)");
        } catch (Throwable t) {
            synchronized (HOOKED_METHOD_KEYS) {
                HOOKED_METHOD_KEYS.remove(key);
            }
            log(Log.ERROR, TAG, "hook parse method failed", t);
        }
    }

    // ------------------------------------------------------------------
    // 2. 添加入口：解除 canAdd 的 size() < 20 判断
    // ------------------------------------------------------------------

    private void hookCanAdd(ClassLoader classLoader) {
        try {
            Class<?> clazz = findClassIfExists(USER_PANEL_VIEW, classLoader);
            if (clazz == null) {
                log(Log.WARN, TAG, "hook canAdd skipped: UserPanelView not found");
                return;
            }
            final Method busyMethod = findBusyMethod(clazz);
            if (busyMethod == null) {
                log(Log.WARN, TAG, "hook canAdd skipped: busy method not found");
                return;
            }
            Method target = null;
            for (String name : CAN_ADD_NAMES) {
                try {
                    Method m = clazz.getDeclaredMethod(name, String.class);
                    if (m.getReturnType() == boolean.class) {
                        target = m;
                        break;
                    }
                } catch (Throwable ignored) {
                    // 该方法名在当前版本不存在，继续试下一个
                }
            }
            if (target == null) {
                // 未来版本再改名时的兜底：全类只有一个 (String) -> boolean 才能用
                target = findSingleStringBoolean(clazz);
            }
            if (target == null) {
                log(Log.WARN, TAG, "hook canAdd skipped: canAdd method not found");
                return;
            }
            hook(target).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        // 只去掉数量上限，保留原来的状态限制
                        Boolean editing = callBoolean(busyMethod, chain.getThisObject());
                        if (editing == null) {
                            return chain.proceed();
                        }
                        return !editing;
                    });
            log(Log.INFO, TAG, "canAdd hooked -> " + target.getDeclaringClass().getName()
                    + "#" + target.getName() + "(String), busy = " + busyMethod.getName() + "()");
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "hook canAdd failed", t);
        }
    }

    /** 无参 boolean 的忙碌判据：先 V()，再 isEditAnimating()。 */
    private static Method findBusyMethod(Class<?> clazz) {
        for (String name : BUSY_NAMES) {
            try {
                Method m = clazz.getDeclaredMethod(name);
                if (m.getReturnType() == boolean.class) {
                    return m;
                }
            } catch (Throwable ignored) {
                // 继续下一个候选
            }
        }
        return null;
    }

    private static Method findSingleStringBoolean(Class<?> clazz) {
        Method found = null;
        try {
            for (Method m : clazz.getDeclaredMethods()) {
                if (m.getReturnType() != boolean.class) {
                    continue;
                }
                Class<?>[] params = m.getParameterTypes();
                if (params.length != 1 || params[0] != String.class) {
                    continue;
                }
                if (found != null) {
                    return null;
                }
                found = m;
            }
        } catch (Throwable ignored) {
        }
        return found;
    }

    // ------------------------------------------------------------------
    // 3. 添加后摆放：p0 里没有 EDIT_OCCUPANCY 占位时末尾补一个
    // ------------------------------------------------------------------

    /**
     * hook UserPanelView#d(AppLabelData)。
     * 原方法先 o0.add(data)，再用 p0 里 EDIT_OCCUPANCY 的下标当插入位置；
     * 满 20 后 p0 没有占位，indexOf 得到 -1，被 Math.max 拉成 0，于是覆盖顶部图标。
     * 这里在原方法执行前补一个占位在末尾，插入位置就落在末尾。
     */
    private boolean hookAddToEnd(ClassLoader classLoader) {
        try {
            Class<?> panelView = findClassIfExists(USER_PANEL_VIEW, classLoader);
            Class<?> appLabelData = findClassIfExists(APP_LABEL_DATA, classLoader);
            if (panelView == null || appLabelData == null) {
                return false;
            }
            Method target = null;
            for (String name : ADD_NAMES) {
                try {
                    Method m = panelView.getDeclaredMethod(name, appLabelData);
                    if (m.getReturnType() == void.class) {
                        target = m;
                        break;
                    }
                } catch (Throwable ignored) {
                    // 继续下一个候选
                }
            }
            if (target == null) {
                // 方法名再被混淆时的兜底：每个版本只有一个 (AppLabelData) -> void
                target = findMethod(panelView, "void", appLabelData);
            }
            if (target == null) {
                return false;
            }
            hook(target).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        appendOccupancyIfMissing(chain.getThisObject());
                        return chain.proceed();
                    });
            log(Log.INFO, TAG, "add-to-end hooked -> "
                    + target.getDeclaringClass().getName() + "#" + target.getName() + "(AppLabelData)");
            return true;
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "hook add-to-end failed", t);
            return false;
        }
    }

    /** 显示列表 p0 里没有 EDIT_OCCUPANCY 占位时，把 n0 追加到末尾。 */
    @SuppressWarnings("unchecked")
    private void appendOccupancyIfMissing(Object panelView) {
        try {
            Object display = getField(panelView, "p0");
            if (!(display instanceof List)) {
                return;
            }
            Object placeholder = getField(panelView, "n0");
            if (placeholder == null) {
                return;
            }
            List<Object> list = (List<Object>) display;
            if (list.indexOf(placeholder) >= 0) {
                return;
            }
            list.add(placeholder);
            int position = list.size() - 1;
            try {
                Object userListPanel = getField(panelView, "d0");
                Object userList = callNoArg(userListPanel, "getMUserList");
                Object adapter = callNoArg(userList, "getAdapter");
                if (adapter != null) {
                    callMethod(adapter, "notifyItemInserted", new Class<?>[]{int.class}, position);
                }
            } catch (Throwable t) {
                log(Log.WARN, TAG, "notify placeholder failed", t);
            }
            log(Log.INFO, TAG, "EDIT_OCCUPANCY placeholder appended at " + position);
        } catch (Throwable t) {
            log(Log.WARN, TAG, "append placeholder failed", t);
        }
    }

    // ------------------------------------------------------------------
    // 4. 老版本（<= 17.11.2）的编辑面板：满 20 没有空位时追加到末尾
    // ------------------------------------------------------------------

    private void hookUpdateEditLabel(ClassLoader classLoader) {
        try {
            Class<?> appLabelDataClass = findClassIfExists(APP_LABEL_DATA, classLoader);
            Class<?> viewTypeClass = findClassIfExists(VIEW_TYPE, classLoader);
            if (appLabelDataClass == null || viewTypeClass == null) {
                return;
            }
            final Object editOccupancy = getStaticField(viewTypeClass, "EDIT_OCCUPANCY");
            Class<?> panelView = findClassIfExists(USER_PANEL_VIEW, classLoader);
            if (panelView == null) {
                return;
            }
            Method m = panelView.getDeclaredMethod("updateEditLabelAndScroll2LastUserData",
                    int.class, appLabelDataClass, boolean.class);
            hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        List<Object> args = chain.getArgs();
                        int index = (int) args.get(0);
                        Object appLabelData = args.get(1);
                        Object panelViewObj = chain.getThisObject();

                        @SuppressWarnings("unchecked")
                        List<Object> panelData = (List<Object>) getField(panelViewObj, "mPanelData");
                        if (panelData.indexOf(appLabelData) >= 0) {
                            return chain.proceed();
                        }

                        boolean hasOccupancy = false;
                        if (index >= 0 && index < panelData.size()) {
                            Object item = panelData.get(index);
                            Object viewType = callNoArg(item, "getViewType");
                            if (viewType == editOccupancy) {
                                hasOccupancy = true;
                            }
                        }
                        if (hasOccupancy) {
                            return chain.proceed();
                        }

                        panelData.add(appLabelData);
                        int insertPos = panelData.size() - 1;
                        Object userListPanel = getField(panelViewObj, "mUserListPanel");
                        Object userList = callNoArg(userListPanel, "getMUserList");
                        Object adapter = callNoArg(userList, "getAdapter");
                        if (adapter != null) {
                            callMethod(adapter, "notifyItemInserted",
                                    new Class<?>[]{int.class}, insertPos);
                        }
                        callMethod(userList, "scrollToPosition", new Class<?>[]{int.class}, insertPos);
                        return null;
                    });
            log(Log.INFO, TAG, "updateEditLabel hooked");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "hook updateEditLabel failed (older layout only)", t);
        }
    }

    private void hookPerformAdd(ClassLoader classLoader) {
        try {
            Class<?> appLabelDataClass = findClassIfExists(APP_LABEL_DATA, classLoader);
            Class<?> viewTypeClass = findClassIfExists(VIEW_TYPE, classLoader);
            Class<?> panelView = findClassIfExists(USER_PANEL_VIEW, classLoader);
            if (appLabelDataClass == null || viewTypeClass == null || panelView == null) {
                return;
            }
            final Object editOccupancy = getStaticField(viewTypeClass, "EDIT_OCCUPANCY");
            Method m = panelView.getDeclaredMethod("performAdd", appLabelDataClass);
            hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        Object panelViewObj = chain.getThisObject();
                        @SuppressWarnings("unchecked")
                        List<Object> panelData = (List<Object>) getField(panelViewObj, "mPanelData");
                        boolean hasOccupancy = false;
                        for (Object item : panelData) {
                            Object viewType = callNoArg(item, "getViewType");
                            if (viewType == editOccupancy) {
                                hasOccupancy = true;
                                break;
                            }
                        }
                        if (hasOccupancy) {
                            return result;
                        }
                        Object userListPanel = getField(panelViewObj, "mUserListPanel");
                        Object userList = callNoArg(userListPanel, "getMUserList");
                        callMethod(userList, "scrollToPosition",
                                new Class<?>[]{int.class}, panelData.size());
                        return result;
                    });
            log(Log.INFO, TAG, "performAdd hooked");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "hook performAdd failed (older layout only)", t);
        }
    }

    // ------------------------------------------------------------------
    // 反射小工具（新 API 不带 XposedHelpers，自己实现最常用的几个）
    // ------------------------------------------------------------------

    private static Class<?> findClassIfExists(String name, ClassLoader classLoader) {
        try {
            return Class.forName(name, false, classLoader);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Field findField(Class<?> clazz, String name) {
        for (Class<?> c = clazz; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (Throwable ignored) {
                // 往父类继续找
            }
        }
        return null;
    }

    private static Object getField(Object target, String name) {
        Field f = findField(target.getClass(), name);
        if (f == null) {
            throw new IllegalStateException("field " + name + " not found on "
                    + target.getClass().getName());
        }
        try {
            return f.get(target);
        } catch (Throwable t) {
            throw new IllegalStateException("read field " + name + " failed", t);
        }
    }

    private static Object getStaticField(Class<?> clazz, String name) {
        Field f = findField(clazz, name);
        if (f == null) {
            throw new IllegalStateException("static field " + name + " not found on "
                    + clazz.getName());
        }
        try {
            return f.get(null);
        } catch (Throwable t) {
            throw new IllegalStateException("read static field " + name + " failed", t);
        }
    }

    private static Object callNoArg(Object target, String name) {
        return callMethod(target, name, new Class<?>[0]);
    }

    private static Object callMethod(Object target, String name, Class<?>[] signature, Object... args) {
        Method m = findMethodByName(target.getClass(), name, signature);
        if (m == null) {
            throw new IllegalStateException("method " + name + " not found on "
                    + target.getClass().getName());
        }
        try {
            m.setAccessible(true);
            return m.invoke(target, args);
        } catch (Throwable t) {
            throw new IllegalStateException("call " + name + " failed", t);
        }
    }

    private static Method findMethodByName(Class<?> clazz, String name, Class<?>[] signature) {
        for (Class<?> c = clazz; c != null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals(name)) {
                    continue;
                }
                Class<?>[] actual = m.getParameterTypes();
                if (actual.length != signature.length) {
                    continue;
                }
                boolean match = true;
                for (int i = 0; i < signature.length; i++) {
                    if (!actual[i].isAssignableFrom(signature[i])
                            && !signature[i].isAssignableFrom(actual[i])) {
                        match = false;
                        break;
                    }
                }
                if (match) {
                    return m;
                }
            }
        }
        return null;
    }

    private static Boolean callBoolean(Method method, Object target) {
        try {
            method.setAccessible(true);
            Object value = method.invoke(target);
            return value instanceof Boolean ? (Boolean) value : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 按“返回类型 + 参数类型”精确匹配方法，绕开混淆后的方法名。
     * 参数写成 Collection.class（或 List.class）时按“任意 Collection 实现”放宽匹配：
     * 17.13.0 起这些方法的形参从 List 变成了具体 ArrayList，
     * 未来也可能变成 Collection 这类抽象类型。
     */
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
                    Class<?> want = params[i];
                    if (Collection.class.isAssignableFrom(want)) {
                        if (!Collection.class.isAssignableFrom(actual[i])) {
                            match = false;
                            break;
                        }
                    } else if (!actual[i].getName().equals(want.getName())) {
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
}
