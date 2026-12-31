package com.henrique.tvbridge;
import android.content.Context;
import android.provider.Settings;
/** Com WRITE_SECURE_SETTINGS (concedida uma vez via ADB), religa a
 *  acessibilidade sozinho — Android TV 14 desliga serviços ao reiniciar. */
public class SelfEnable {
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
}
