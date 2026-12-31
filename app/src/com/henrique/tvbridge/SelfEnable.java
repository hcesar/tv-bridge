package com.henrique.tvbridge;
import android.content.Context;
import android.provider.Settings;
/** Com WRITE_SECURE_SETTINGS (concedida uma vez via ADB), religa a
 *  acessibilidade sozinho — Android TV 14 desliga serviços ao reiniciar. */
public class SelfEnable {
    public static final String ALLOW_CMD =
            "appops set com.henrique.tvbridge ACCESS_RESTRICTED_SETTINGS allow";
    public static final String GRANT_CMD =
            "pm grant com.henrique.tvbridge android.permission.WRITE_SECURE_SETTINGS";

    /** True se já temos WRITE_SECURE_SETTINGS (senão não dá para religar sozinho). */
    public static boolean canWriteSecure(Context c) {
        return c.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    public static boolean tryEnable(Context c) {
        try {
            String me = c.getPackageName() + "/" + TvAccessibilityService.class.getName();
            String cur = Settings.Secure.getString(c.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (cur == null) cur = "";
            if (!cur.contains(me)) {
                String next = cur.isEmpty() ? me : cur + ":" + me;
                Settings.Secure.putString(c.getContentResolver(),
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, next);
            }
            Settings.Secure.putInt(c.getContentResolver(),
                    Settings.Secure.ACCESSIBILITY_ENABLED, 1);
            return true;
        } catch (Exception e) { return false; }
    }

    /**
     * Removes this service from the enabled list and adds it again, so Android
     * binds it even if it stayed listed while blocked.
     */
    static void rebind(Context c) {
        try {
            String me = c.getPackageName() + "/" + TvAccessibilityService.class.getName();
            String cur = Settings.Secure.getString(c.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            StringBuilder others = new StringBuilder();
            for (String s : (cur == null ? "" : cur).split(":")) {
                if (s.isEmpty() || s.equals(me)) continue;
                if (others.length() > 0) others.append(':');
                others.append(s);
            }
            Settings.Secure.putString(c.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, others.toString());
        } catch (Exception ignored) { }
        tryEnable(c);
    }
}
