package app.reelpilot;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Все настройки приложения в одном месте. */
public class Prefs {
    public static final String[] ACTIONS = {"like", "repost", "readc", "writec", "share", "dm_react"};
    public static final String[] ACTION_TITLES = {
            "Лайк",
            "Репост",
            "Открыть и полистать комментарии",
            "Написать комментарий из списка",
            "Отправить рилс другу",
            "Реакции на рилсы в Директе"
    };
    public static final String DEFAULT_FRIENDS = "tourist_n1\nsofiya_zhidikova";

    private final SharedPreferences sp;

    public Prefs(Context c) {
        sp = c.getSharedPreferences("cfg", Context.MODE_PRIVATE);
    }

    public boolean on(String a) { return sp.getBoolean(a + "_on", !a.equals("writec")); }

    public int min(String a) {
        int def = "dm_react".equals(a) ? 600
                : (("like".equals(a) || "repost".equals(a) || "share".equals(a)) ? 300 : 180);
        return sp.getInt(a + "_min", def);
    }

    public int max(String a) {
        int def = "dm_react".equals(a) ? 1200
                : ("share".equals(a) ? 600
                : (("like".equals(a) || "repost".equals(a)) ? 480 : 360));
        return sp.getInt(a + "_max", def);
    }

    public void setAction(String a, boolean on, int min, int max) {
        if (min < 10) min = 10;
        if (max < min) max = min;
        sp.edit().putBoolean(a + "_on", on).putInt(a + "_min", min).putInt(a + "_max", max).apply();
    }

    /** Листать самим приложением (выключить, если включена автопрокрутка в самом Instagram). */
    public boolean selfScroll() { return sp.getBoolean("self_scroll", true); }
    /** Если конец ролика определить не удалось — сколько смотреть (сек). */
    public int fbMin() { return sp.getInt("fb_min", 20); }
    public int fbMax() { return sp.getInt("fb_max", 40); }
    /** Максимум времени на один рилс (сек). */
    public int maxWatch() { return sp.getInt("max_watch", 180); }

    public void setWatch(boolean self, int fbMin, int fbMax, int maxWatch) {
        if (fbMin < 3) fbMin = 3;
        if (fbMax < fbMin) fbMax = fbMin;
        if (maxWatch < 10) maxWatch = 10;
        sp.edit().putBoolean("self_scroll", self).putInt("fb_min", fbMin).putInt("fb_max", fbMax)
                .putInt("max_watch", maxWatch).apply();
    }

    public String commentsRaw() { return sp.getString("comments", ""); }
    public void setComments(String s) { sp.edit().putString("comments", s).apply(); }

    public List<String> comments() {
        List<String> out = new ArrayList<String>();
        for (String line : commentsRaw().split("\n")) {
            String t = line.trim();
            if (t.length() > 0) out.add(t);
        }
        return out;
    }

    public String friendsRaw() { return sp.getString("friends", DEFAULT_FRIENDS); }
    public void setFriends(String s) { sp.edit().putString("friends", s).apply(); }

    public List<String> friends() {
        List<String> out = new ArrayList<String>();
        for (String line : friendsRaw().split("\n")) {
            String t = line.trim();
            if (t.startsWith("@")) t = t.substring(1).trim();
            if (t.length() > 0) out.add(t);
        }
        return out;
    }

    /** Ключи сообщений в Директе, на которые уже поставили реакцию (храним до 200 последних). */
    public boolean isDmReacted(String key) {
        Set<String> s = sp.getStringSet("dm_reacted", null);
        return s != null && s.contains(key);
    }

    public void markDmReacted(String key) {
        Set<String> cur = sp.getStringSet("dm_reacted", null);
        Set<String> next = cur == null ? new HashSet<String>() : new HashSet<String>(cur);
        if (next.size() > 200) next.clear();
        next.add(key);
        sp.edit().putStringSet("dm_reacted", next).apply();
    }

    /** Пассивная запись поведения пользователя в profile_log.csv, когда Пилот на Стопе. */
    public boolean recordProfile() { return sp.getBoolean("record_profile", false); }
    public void setRecordProfile(boolean on) { sp.edit().putBoolean("record_profile", on).apply(); }
}
