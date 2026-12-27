package xiaojw.byd.core;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 版本适配表的安全校验。
 *
 * 版本表里的类名 / 方法名最终会被 {@link xiaojw.byd.hook.WxCodeHook} 直接交给
 * XposedHelpers.findClass / callStaticMethod 做反射调用，属于**可执行面**。
 * 之前任何来源的 JSON（控制台配置、探测结果、外置配置文件、甚至导出广播）
 * 都能原样进入这张表，等于把「在微信进程里调任意无参静态方法」暴露给了所有
 * 能触达配置的地方。
 *
 * 这里只做字符串层面的白名单；「这个类到底是不是微信自己的」由 WxCodeHook
 * 在加载之后再用 ClassLoader 确认一次。
 */
public final class TableSanitizer {

    /** 类名：点分标识符；不允许 / ; 空白 等注入字符 */
    private static final Pattern CLASS_NAME =
            Pattern.compile("^[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)+$");
    /** 方法名：微信混淆后基本都是单字母，留一点余量 */
    private static final Pattern METHOD_NAME =
            Pattern.compile("^[A-Za-z_$][A-Za-z0-9_$]{0,3}$");
    /** 字段名：LoginTask 的角色映射 */
    private static final Pattern FIELD_NAME =
            Pattern.compile("^[A-Za-z_$][A-Za-z0-9_$]{0,31}$");

    /** 明显不是微信的包：一律拒绝（系统类 / 框架类 / Xposed 自身 / 本模块自身） */
    private static final String[] DENY_PREFIX = {
            "java.", "javax.", "android.", "androidx.", "dalvik.", "sun.", "com.sun.",
            "kotlin.", "org.json.", "org.apache.", "de.robv.", "io.github.linbailo."
    };

    private TableSanitizer() {}

    public static boolean safeClassName(String s) {
        if (s == null || s.isEmpty() || s.length() > 200) return false;
        if (!CLASS_NAME.matcher(s).matches()) return false;
        for (String p : DENY_PREFIX) {
            if (s.startsWith(p)) return false;
        }
        return true;
    }

    public static boolean safeMethodName(String s) {
        return s != null && METHOD_NAME.matcher(s).matches();
    }

    public static boolean safeFieldName(String s) {
        return s != null && FIELD_NAME.matcher(s).matches();
    }

    /** 一条版本条目（合并后）的四个类名 + 两个方法名是否都合法 */
    public static boolean entrySafe(String j1, String c, String a1, String a7,
                                    String staticMethod, String instanceMethod) {
        return safeClassName(j1) && safeClassName(c)
                && safeClassName(a1) && safeClassName(a7)
                && safeMethodName(staticMethod) && safeMethodName(instanceMethod);
    }

    /**
     * 清理一份版本表 JSON：丢掉类名 / 方法名不合法的版本条目与字段映射。
     * 全部被丢弃（或解析失败）时返回 ""，调用方应视为「这张表不可信」。
     */
    public static String sanitize(String json) {
        if (json == null || json.isEmpty()) return "";
        try {
            JSONObject root = new JSONObject(json);

            JSONObject common = root.optJSONObject("common");
            if (common != null) {
                if (!safeMethodName(common.optString("j1_static_method", ""))) {
                    common.remove("j1_static_method");
                }
                if (!safeMethodName(common.optString("j1_instance_method", ""))) {
                    common.remove("j1_instance_method");
                }
            }

            JSONObject vs = root.optJSONObject("versions");
            JSONObject table = vs != null ? vs : root;

            List<String> drop = new ArrayList<>();
            for (Iterator<String> it = table.keys(); it.hasNext(); ) {
                String ver = it.next();
                if (ver.startsWith("_")) continue;
                JSONObject o = table.optJSONObject(ver);
                if (o == null) {
                    drop.add(ver);
                    continue;
                }
                // 片段里可能又包了一层 versions
                JSONObject nested = o.optJSONObject("versions");
                if (nested != null) {
                    JSONObject inner = nested.optJSONObject(ver);
                    if (inner != null) o = inner;
                }
                if (!safeClassName(o.optString("j1", ""))
                        || !safeClassName(o.optString("c", ""))
                        || !safeClassName(o.optString("a1", ""))
                        || !safeClassName(o.optString("a7", ""))) {
                    drop.add(ver);
                    continue;
                }
                if (o.has("j1_static_method") && !safeMethodName(o.optString("j1_static_method", ""))) {
                    o.remove("j1_static_method");
                }
                if (o.has("j1_instance_method") && !safeMethodName(o.optString("j1_instance_method", ""))) {
                    o.remove("j1_instance_method");
                }
                JSONObject lt = o.optJSONObject("loginTask");
                if (lt != null) {
                    List<String> roleDrop = new ArrayList<>();
                    for (Iterator<String> lk = lt.keys(); lk.hasNext(); ) {
                        String role = lk.next();
                        if (!safeFieldName(lt.optString(role, ""))) roleDrop.add(role);
                    }
                    for (String r : roleDrop) lt.remove(r);
                }
            }
            for (String k : drop) table.remove(k);

            return table.length() == 0 ? "" : root.toString();
        } catch (Throwable t) {
            return "";
        }
    }
}
