package app.reelpilot;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.hardware.HardwareBuffer;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Главная часть: служба специальных возможностей.
 * Видит экран Instagram, делает свайпы и нажатия, показывает плавающую кнопку Старт/Стоп.
 */
public class ReelService extends AccessibilityService {

    static final String IG = "com.instagram.android";
    static volatile ReelService instance;

    // Пороги сравнения кадров (средняя разница яркости 0..255)
    static final float MATCH = 11f;     // кадр «такой же, как в начале ролика»
    static final float DIVERGE = 18f;   // кадр «точно уже другой»
    static final int START_FRAMES = 3;  // сколько кадров начала ролика запоминаем

    final Handler h = new Handler(Looper.getMainLooper());
    final Random rnd = new Random();
    Prefs p;

    volatile boolean running = false;
    volatile boolean busy = false;      // идёт действие (лайк/комменты и т.п.)
    boolean swiping = false;

    // Плавающая панель
    WindowManager wm;
    LinearLayout overlay;
    TextView btn, dumpBtn;
    WindowManager.LayoutParams lp;

    // Состояние текущего рилса
    int reelNo = 0;
    long reelStart;
    long fallbackMs;
    long reelDurationMs = -1;
    String curReelKey = "";
    boolean reelLiked;
    boolean reelReposted;
    boolean reelShared;
    boolean reelCommented;
    String pendingKey = "";
    int pendingKeyTicks = 0;
    long noButtonsSince;
    // Настроение текущей сессии (меняется на старте и каждые 15-30 мин, чтобы сессии не были под копирку)
    int moodSkipPct = 34;    // порог раннего скипа (0..moodSkipPct)
    int moodMidPct = 64;     // порог ухода с середины (moodSkipPct..moodMidPct)
    int moodFullPct = 83;    // порог полного досмотра (moodMidPct..moodFullPct), остальное — пересмотр
    long nextMoodAt = 0;
    boolean rightHand = true; // активная рука: 75% правая, 25% левая (переключается раз в 10-20 мин)
    long nextHandAt = 0;

    // Человеческий профиль просмотра текущего ролика (база по статистике 384 рилсов + настроение сессии)
    long earlySkipMs;        // > 0: ранний скип (2.0-6.8 с, ~34%), «не зацепило»
    float midSkipRatio;      // > 0: бросить на середине (35-78% длины, ~30%)
    long midSkipFallbackMs;  // фолбэк для midSkip, если нет полосы прогресса (8-15 с)
    long rewatchExtraMs;     // > 0: пересмотр на второй круг (4-15 с, ~17%)
    long actionMinWatchMs;   // не ставить лайк/репост/коммент раньше этого времени
    int quickSkipStreak;     // короткая серия быстрых скипов (до 3-4 подряд)
    int noButtonsSwipes;     // сколько раз подряд свайпнули «карточку без кнопок» (страховка от залипания)
    long nextBreakAt;        // когда сделать короткую «паузу отвлёкся»
    long breakUntil;         // до какого момента идёт пауза
    final List<int[]> startSigs = new ArrayList<int[]>();
    boolean diverged;
    int matchStreak;
    float lastDist = -1;
    float prevProgress = -1;
    float firstProgress = -1;
    boolean progressSeen;

    // История обработанных роликов (чтобы не лайкать / не репостить / не отправлять повторно)
    final LinkedHashSet<String> likedReels = new LinkedHashSet<String>();
    final LinkedHashSet<String> repostedReels = new LinkedHashSet<String>();
    final LinkedHashSet<String> sharedReels = new LinkedHashSet<String>();
    int lastFriendIdx = -1;
    boolean dmReactNext = true;
    static final String[] DM_EMOJIS = {"😂", "❤️", "🔥"};

    // Скриншоты для определения конца ролика
    boolean shotsOk = Build.VERSION.SDK_INT >= 30;
    boolean shotPending;
    long lastShot;
    int shotFails;

    // Таймеры действий
    final long[] nextAt = new long[Prefs.ACTIONS.length];
    long lastActionEnd;
    int lastCommentIdx = -1;
    long pausedAt;
    boolean lastReels = true;

    /**
     * Корень окна Instagram, если он сейчас верхнее приложение.
     * Системные окошки и предупреждения поверх (не приложения) не считаются, чтобы не сбивать таймер.
     */
    AccessibilityNodeInfo igRoot() {
        try {
            for (AccessibilityWindowInfo w : getWindows()) {
                if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                AccessibilityNodeInfo r = w.getRoot();
                if (r == null || r.getPackageName() == null) continue;
                if (getPackageName().contentEquals(r.getPackageName())) continue;
                return IG.contentEquals(r.getPackageName()) ? r : null; // первое сверху окно приложения
            }
        } catch (Throwable ignored) { }
        AccessibilityNodeInfo r = getRootInActiveWindow();
        return r != null && r.getPackageName() != null && IG.contentEquals(r.getPackageName()) ? r : null;
    }

    @Override
    protected void onServiceConnected() {
        instance = this;
        p = new Prefs(this);
        showButton();
        refreshRecorder();
        Journal.add("Служба включена. Открой Reels и нажми ▶ на плавающей кнопке.");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent e) { }

    @Override
    public void onInterrupt() { }

    @Override
    public void onDestroy() {
        running = false;
        flushRecReel();
        h.removeCallbacksAndMessages(null);
        try { if (overlay != null) wm.removeView(overlay); } catch (Throwable ignored) { }
        instance = null;
        super.onDestroy();
    }

    // ------------------------------------------------------------------ Плавающая кнопка

    void showButton() {
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        overlay = new LinearLayout(this);
        overlay.setOrientation(LinearLayout.HORIZONTAL);
        overlay.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(60);
        bg.setColor(0xCC222222);
        overlay.setBackground(bg);

        btn = new TextView(this);
        btn.setTextColor(Color.WHITE);
        btn.setTextSize(15);
        btn.setPadding(32, 20, 24, 20);
        overlay.addView(btn);

        dumpBtn = new TextView(this);
        dumpBtn.setText("📷");
        dumpBtn.setTextColor(Color.WHITE);
        dumpBtn.setTextSize(16);
        dumpBtn.setPadding(20, 20, 28, 20);
        dumpBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { dumpScreen(); }
        });
        overlay.addView(dumpBtn);

        lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.x = 24;
        lp.y = 140;
        btn.setOnTouchListener(new View.OnTouchListener() {
            float sx, sy; int ox, oy; boolean moved; boolean longDone;
            final Runnable longPress = new Runnable() {
                public void run() { longDone = true; dumpScreen(); }
            };
            public boolean onTouch(View v, MotionEvent ev) {
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        sx = ev.getRawX(); sy = ev.getRawY(); ox = lp.x; oy = lp.y;
                        moved = false; longDone = false;
                        h.postDelayed(longPress, 900);
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dx = ev.getRawX() - sx, dy = ev.getRawY() - sy;
                        if (Math.abs(dx) > 35 || Math.abs(dy) > 35) { moved = true; h.removeCallbacks(longPress); }
                        if (moved) { lp.x = ox + (int) dx; lp.y = oy + (int) dy; wm.updateViewLayout(overlay, lp); }
                        return true;
                    case MotionEvent.ACTION_UP:
                        h.removeCallbacks(longPress);
                        if (!moved && !longDone) toggle();
                        return true;
                }
                return false;
            }
        });
        wm.addView(overlay, lp);
        updateButton("▶ Старт");
    }

    void updateButton(String text) {
        if (btn == null || overlay == null) return;
        btn.setText(text);
        int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
        if (running) flags |= WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON; // экран не гаснет, пока работаем
        if (lp.flags != flags) { lp.flags = flags; try { wm.updateViewLayout(overlay, lp); } catch (Throwable ignored) { } }
    }

    void toggle() {
        if (running) stop("Остановлено кнопкой");
        else start();
    }

    void start() {
        p = new Prefs(this);
        flushRecReel();
        h.removeCallbacks(recTick);
        running = true;
        long now = SystemClock.elapsedRealtime();
        for (int i = 0; i < Prefs.ACTIONS.length; i++) nextAt[i] = now + randSec(p.min(Prefs.ACTIONS[i]), p.max(Prefs.ACTIONS[i]));
        lastActionEnd = now;
        shotFails = 0;
        shotsOk = Build.VERSION.SDK_INT >= 30;
        pausedAt = 0;
        quickSkipStreak = 0;
        noButtonsSwipes = 0;
        breakUntil = 0;
        nextBreakAt = now + randSec(1200, 2400); // короткая «пауза отвлёкся» раз в 20-40 мин
        pickSessionMood(now);
        pickHand(now);
        resetReel();
        Journal.add("Старт" + (p.selfScroll() ? "" : " (листает сам Instagram, я только делаю действия)"));
        h.removeCallbacks(tick);
        h.post(tick);
    }

    void stop(String why) {
        running = false;
        h.removeCallbacks(tick);
        Journal.add(why);
        refreshRecorder();
    }

    // ------------------------------------------------------------------ Пассивная запись профиля пользователя

    static final SimpleDateFormat CSV_TS = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
    String recAuthor = "";
    String recPendingAuthor = "";
    int recPendingTicks = 0;
    long recReelStart = 0;
    long recDurationMs = -1;
    int recCommentsCnt = -1;
    boolean recLiked = false;
    boolean recReposted = false;
    long recCommentStart = 0;
    long recCommentTotalMs = 0;
    String recOtherTab = "";
    long recOtherStart = 0;
    long recSessionStart = 0;
    long recLastIgSeen = 0;

    void refreshRecorder() {
        p = new Prefs(this);
        h.removeCallbacks(recTick);
        if (running) return;
        if (p.recordProfile()) {
            updateButton("▶ Старт 🔴");
            h.postDelayed(recTick, 1000);
        } else {
            flushRecReel();
            updateButton("▶ Старт");
        }
    }

    final Runnable recTick = new Runnable() {
        public void run() {
            if (running || !p.recordProfile()) return;
            long delay = 1000;
            try { delay = recordStep(); } catch (Throwable ignored) { }
            h.postDelayed(this, delay);
        }
    };

    long recordStep() {
        long now = SystemClock.elapsedRealtime();
        AccessibilityNodeInfo root = igRoot();
        if (root == null) {
            flushRecReel();
            flushRecOtherTab(now);
            if (recSessionStart > 0 && now - recLastIgSeen > 30000) {
                appendProfileCsv("session_end", "", now - recSessionStart, -1, -1, false, false, 0);
                recSessionStart = 0;
            }
            return 3000; // Instagram не на экране — проверяем реже, бережём батарею
        }
        if (recSessionStart == 0) {
            recSessionStart = now;
            appendProfileCsv("session_start", "", 0, -1, -1, false, false, 0);
        }
        recLastIgSeen = now;

        boolean pager = find(root, new Match() {
            public boolean ok(AccessibilityNodeInfo x) {
                String id = x.getViewIdResourceName();
                return id != null && id.endsWith("/clips_viewer_view_pager") && x.isVisibleToUser();
            }
        }) != null;
        boolean buttons = reelButtonsVisible(root);
        boolean clipsSelected = isTabSelected(root, "/clips_tab");

        if (pager && buttons) {
            flushRecOtherTab(now);
            // Если только что закрыли шторку комментариев этого ролика — прибавим время в комментариях
            if (recCommentStart > 0) {
                recCommentTotalMs += (now - recCommentStart);
                recCommentStart = 0;
            }
            String author = detectReelKey(root);
            if (author.length() > 0) {
                if (recAuthor.length() == 0) {
                    startRecReel(author, now);
                } else if (!recAuthor.equals(author)) {
                    if (author.equals(recPendingAuthor)) {
                        if (++recPendingTicks >= 2) {
                            flushRecReel();
                            startRecReel(author, now);
                        }
                    } else {
                        recPendingAuthor = author;
                        recPendingTicks = 1;
                    }
                } else {
                    recPendingAuthor = "";
                    recPendingTicks = 0;
                }
            }
            if (recAuthor.length() > 0) {
                // Обновляем длительность, число комментов, лайк, репост
                if (recDurationMs < 0) recDurationMs = readScrubberDuration(root);
                if (recCommentsCnt < 0) recCommentsCnt = readCommentCount();
                if (!recLiked && isLikeSelected(root)) recLiked = true;
                if (!recReposted && isRepostSelected(root)) recReposted = true;
            }
            return 1000;
        }

        // Если мы в шторке комментариев поверх Reels (clips_tab выбран, кнопок ролика нет)
        if (clipsSelected && !buttons && recAuthor.length() > 0) {
            if (recCommentStart == 0) recCommentStart = now;
            return 1000;
        }

        // Другой раздел Instagram (Директ, лента, поиск, профиль)
        flushRecReel();
        String tab = isTabSelected(root, "/direct_tab") ? "tab_direct"
                : (isTabSelected(root, "/feed_tab") ? "tab_feed" : "tab_other");
        if (!tab.equals(recOtherTab)) {
            flushRecOtherTab(now);
            recOtherTab = tab;
            recOtherStart = now;
        }
        return 1000;
    }

    void startRecReel(String author, long now) {
        recAuthor = author;
        recPendingAuthor = "";
        recPendingTicks = 0;
        recReelStart = now;
        recDurationMs = -1;
        recCommentsCnt = -1;
        recLiked = false;
        recReposted = false;
        recCommentStart = 0;
        recCommentTotalMs = 0;
    }

    void flushRecReel() {
        if (recAuthor.length() == 0 || recReelStart == 0) return;
        long now = SystemClock.elapsedRealtime();
        if (recCommentStart > 0) {
            recCommentTotalMs += (now - recCommentStart);
            recCommentStart = 0;
        }
        long watchMs = now - recReelStart;
        if (watchMs >= 800) {
            appendProfileCsv("reel", recAuthor, watchMs, recDurationMs, recCommentsCnt, recLiked, recReposted, recCommentTotalMs);
        }
        recAuthor = "";
        recReelStart = 0;
    }

    void flushRecOtherTab(long now) {
        if (recOtherTab.length() > 0 && recOtherStart > 0) {
            long dur = now - recOtherStart;
            if (dur >= 2000) appendProfileCsv(recOtherTab, "", dur, -1, -1, false, false, 0);
        }
        recOtherTab = "";
        recOtherStart = 0;
    }

    static boolean isTabSelected(AccessibilityNodeInfo root, final String suffix) {
        return find(root, new Match() {
            public boolean ok(AccessibilityNodeInfo x) {
                String id = x.getViewIdResourceName();
                return id != null && id.endsWith(suffix) && x.isSelected();
            }
        }) != null;
    }

    long readScrubberDuration(AccessibilityNodeInfo root) {
        final int[] wh = screen();
        AccessibilityNodeInfo n = find(root, new Match() {
            public boolean ok(AccessibilityNodeInfo x) {
                String id = x.getViewIdResourceName();
                if (id == null || !id.endsWith("/scrubber") || !x.isVisibleToUser()) return false;
                AccessibilityNodeInfo.RangeInfo r = x.getRangeInfo();
                if (r == null || r.getMax() < 3000f) return false;
                Rect b = new Rect();
                x.getBoundsInScreen(b);
                return b.left >= 0 && b.right <= wh[0] && b.top >= 0 && b.bottom <= wh[1];
            }
        });
        return n != null && n.getRangeInfo() != null ? (long) n.getRangeInfo().getMax() : -1;
    }

    static boolean isLikeSelected(AccessibilityNodeInfo root) {
        AccessibilityNodeInfo b = find(root, new Match() {
            public boolean ok(AccessibilityNodeInfo x) {
                String id = x.getViewIdResourceName();
                return id != null && id.endsWith("/like_button") && x.isVisibleToUser();
            }
        });
        if (b == null) return false;
        String lb = label(b);
        return b.isSelected() || lb.contains("не нравится") || lb.contains("unlike") || lb.contains("убрать отметку");
    }

    static boolean isRepostSelected(AccessibilityNodeInfo root) {
        return find(root, new Match() {
            public boolean ok(AccessibilityNodeInfo x) {
                String id = x.getViewIdResourceName();
                if (id != null && id.contains("count")) return false;
                String s = label(x);
                return x.isVisibleToUser() && x.isSelected() && (s.equals("репост") || s.equals("repost"));
            }
        }) != null;
    }

    void appendProfileCsv(String event, String author, long watchMs, long durMs, int commCnt, boolean liked, boolean reposted, long commTimeMs) {
        try {
            File dir = getExternalFilesDir(null);
            if (dir == null) return;
            File f = new File(dir, "profile_log.csv");
            boolean needHeader = !f.exists() || f.length() == 0;
            FileOutputStream fos = new FileOutputStream(f, true);
            if (needHeader) {
                fos.write("ts,event,author,watch_ms,duration_ms,comments_cnt,liked,reposted,comment_time_ms\n".getBytes("UTF-8"));
            }
            String safeAuthor = author == null ? "" : author.replace(",", "_").replace("\n", " ").trim();
            String line = CSV_TS.format(new Date()) + "," + event + "," + safeAuthor + ","
                    + watchMs + "," + durMs + "," + commCnt + ","
                    + (liked ? 1 : 0) + "," + (reposted ? 1 : 0) + "," + commTimeMs + "\n";
            fos.write(line.getBytes("UTF-8"));
            fos.close();
        } catch (Throwable ignored) { }
    }

    static int countProfileLines(android.content.Context c) {
        try {
            File dir = c.getExternalFilesDir(null);
            if (dir == null) return 0;
            File f = new File(dir, "profile_log.csv");
            if (!f.exists()) return 0;
            BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
            int n = 0;
            while (br.readLine() != null) n++;
            br.close();
            return Math.max(0, n - 1);
        } catch (Throwable ignored) { return 0; }
    }

    // ------------------------------------------------------------------ Главный цикл

    final Runnable tick = new Runnable() {
        public void run() {
            if (!running) return;
            h.postDelayed(this, 500);
            try { step(); } catch (Throwable t) { Journal.add("Ошибка: " + t + " @ " + (t.getStackTrace().length > 0 ? t.getStackTrace()[0] : "")); }
        }
    };

    boolean inCall() {
        try {
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (am == null) return false;
            int m = am.getMode();
            return m == AudioManager.MODE_RINGTONE
                    || m == AudioManager.MODE_IN_CALL
                    || m == AudioManager.MODE_IN_COMMUNICATION;
        } catch (Throwable ignored) { return false; }
    }

    void step() {
        long now = SystemClock.elapsedRealtime();
        if (busy || swiping) return;

        if (inCall()) {
            if (pausedAt == 0) pausedAt = now;
            updateButton("■ Стоп (звонок)");
            return;
        }

        AccessibilityNodeInfo root = igRoot();
        if (root == null) {
            // Instagram закрыт или поверх открыто другое приложение: ставим ролик на паузу, а не сбрасываем
            if (pausedAt == 0) pausedAt = now;
            updateButton("■ Стоп (жду Instagram)");
            return;
        }
        if (pausedAt != 0) {
            long away = now - pausedAt;
            pausedAt = 0;
            if (away > 60000) resetReel();
            else { reelStart += away; lastShot = now; }
        }

        if (closePopup(root)) return;

        if (bottomSheetOpen(root)) {
            if (now - lastEnsure >= 5000) triggerEnsureReels();
            return;
        }

        // В swipeable_tab_view_pager вкладки Дом/Reels/Директ живут в дереве одновременно:
        // проверяем, что выбрана именно вкладка Reels (если нижняя панель видна) и pager в пределах экрана
        boolean tabBarVisible = find(root, new Match() {
            public boolean ok(AccessibilityNodeInfo x) {
                String id = x.getViewIdResourceName();
                return id != null && id.endsWith("/clips_tab") && x.isVisibleToUser();
            }
        }) != null;
        boolean onClipsTab = !tabBarVisible || isTabSelected(root, "/clips_tab");

        boolean pager = onClipsTab && pagerVisible(root);
        boolean buttons = onClipsTab && reelButtonsVisible(root);
        boolean reels = pager && buttons;
        if (reels != lastReels) { lastReels = reels; Journal.add(reels ? "Вижу Reels" : "Не вижу Reels"); }

        if (!pager) {
            noButtonsSince = 0;
            // В ленте, в шторке комментариев или другом разделе: возвращаемся в Reels (не чаще раза в 8 с)
            if (now - lastEnsure < 8000) return;
            triggerEnsureReels();
            return;
        }
        if (!buttons) {
            if (noButtonsSince == 0) noButtonsSince = now;
            // Если открыта шторка «Поделиться» поверх Reels — закрываем её
            if (shareSheetOpen()) {
                if (now - lastEnsure >= 5000) triggerEnsureReels();
                return;
            }
            // Внутри ленты Reels бывают карточки без кнопок («Рекомендации для вас» и т.п.) — листаем их,
            // но если 3 свайпа подряд не вернули кнопки — значит поверх всё-таки шторка, закрываем её!
            if (now - noButtonsSince > 2500) {
                if (++noButtonsSwipes >= 3) {
                    Journal.add("Кнопки не вернулись после 3 свайпов — закрываю шторку");
                    noButtonsSwipes = 0;
                    noButtonsSince = 0;
                    triggerEnsureReels();
                    return;
                }
                Journal.add("Карточка без кнопок в Reels (рекомендации/вставка), листаю");
                noButtonsSince = 0;
                next();
            }
            return;
        }
        noButtonsSince = 0;
        noButtonsSwipes = 0;

        // Определяем текущий ролик.
        // Когда листаем сами (selfScroll=true), таймер сбрасывается ТОЛЬКО в next() —
        // никогда не сбрасываем его из-за мигания соседних узлов в ViewPager!
        String key = detectReelKey(root);
        if (key.length() > 0) {
            if (curReelKey.length() == 0) {
                curReelKey = key;
                pendingKey = "";
                pendingKeyTicks = 0;
            } else if (!p.selfScroll() && !curReelKey.equals(key)) {
                if (key.equals(pendingKey)) {
                    if (++pendingKeyTicks >= 3) {
                        resetReel();
                        curReelKey = key;
                    }
                } else {
                    pendingKey = key;
                    pendingKeyTicks = 1;
                }
            } else {
                pendingKey = "";
                pendingKeyTicks = 0;
            }
        }

        long watched = now - reelStart;

        // Короткая «человеческая пауза» раз в 20-40 мин (20-55 с)
        if (breakUntil > now) {
            updateButton("■ Стоп (пауза " + ((breakUntil - now) / 1000) + "с)");
            return;
        }
        if (breakUntil != 0) {
            breakUntil = 0;
            reelStart = now;
            watched = 0;
            Journal.add("Пауза закончена, продолжаю");
        }
        if (nextBreakAt > 0 && now >= nextBreakAt && watched < 3000) {
            long dur = randSec(20, 55);
            breakUntil = now + dur;
            nextBreakAt = now + dur + randSec(1200, 2400);
            Journal.add("Короткая пауза (отвлёкся на " + (dur / 1000) + " с)");
            return;
        }
        if (nextMoodAt > 0 && now >= nextMoodAt && watched < 2500) {
            pickSessionMood(now);
        }
        if (nextHandAt > 0 && now >= nextHandAt && watched < 2500) {
            pickHand(now);
        }

        updateButton("■ Стоп  " + (watched / 60000) + ":" + String.format("%02d", (watched / 1000) % 60));

        // 0) Ранний скип («не зацепило», ~34% роликов): листаем через 2.0-6.8 с без действий
        if (p.selfScroll() && earlySkipMs > 0) {
            if (watched >= earlySkipMs) {
                Journal.add("Скип (не зацепило), " + (watched / 1000) + " с");
                next();
            }
            return;
        }

        // 0.5) Бросить на середине (~30% роликов: 35-78% длины или 8-15 с без полосы прогресса)
        if (p.selfScroll() && midSkipRatio > 0f) {
            long targetMid = (reelDurationMs >= 6000)
                    ? Math.max(6000L, (long) (reelDurationMs * midSkipRatio))
                    : midSkipFallbackMs;
            if (watched >= targetMid) {
                Journal.add("Ушёл с середины ролика, " + (watched / 1000) + " с");
                next();
                return;
            }
        }

        // 1) Конец ролика по полосе прогресса (с учётом возможного пересмотра rewatchExtraMs)
        if (p.selfScroll() && checkProgress(root)) {
            if (rewatchExtraMs > 0) {
                // Остаёмся ещё на несколько секунд второго круга, чтобы выглядеть естественно
                if (reelDurationMs >= 3000) {
                    if (watched >= reelDurationMs + rewatchExtraMs) {
                        Journal.add("Конец ролика (пересмотрел), " + watched / 1000 + " с");
                        next();
                        return;
                    }
                } else {
                    rewatchExtraMs = 0;
                    Journal.add("Конец ролика (по полосе прогресса), " + watched / 1000 + " с");
                    next();
                    return;
                }
            } else {
                Journal.add("Конец ролика (по полосе прогресса), " + watched / 1000 + " с");
                next();
                return;
            }
        }

        // 2) Страховка: если знаем точную длительность ролика из scrubber и уже пересмотрели его
        if (p.selfScroll() && reelDurationMs >= 3000 && watched > reelDurationMs + rewatchExtraMs + 3000) {
            Journal.add("Конец ролика (по длительности " + (reelDurationMs / 1000) + " с), смотрел " + watched / 1000 + " с");
            next();
            return;
        }

        // 3) Действия по случайному таймеру (не на 3-й секунде, а после естественного просмотра ролика)
        long minWatchForAction = actionMinWatchMs;
        if (reelDurationMs >= 5000) {
            // Ближе ко второй половине ролика (45-70% длины), но не позже конца - 2.5 с
            long half = (long) (reelDurationMs * 0.50f);
            minWatchForAction = Math.max(4000L, Math.min(half, reelDurationMs - 2500L));
        }
        if (now - lastActionEnd > 15000) {
            for (int i = Prefs.ACTIONS.length - 1; i >= 0; i--) {
                String a = Prefs.ACTIONS[i];
                long needWatch = "dm_react".equals(a) ? 3000L : minWatchForAction;
                if (watched > needWatch && p.on(a) && now >= nextAt[i]) {
                    nextAt[i] = now + randSec(p.min(a), p.max(a));
                    runAction(a);
                    return;
                }
            }
        }

        if (!p.selfScroll()) return;

        // 4) Страховка: максимум времени на рилс
        if (watched > p.maxWatch() * 1000L) { Journal.add("Достигнут максимум " + p.maxWatch() + " с, листаю"); next(); return; }

        // 5) Конец ролика по повтору кадров (или по таймеру, если у короткого ролика нет полосы прогресса)
        if (shotsOk) {
            if (!progressSeen && watched > Math.max(25000, fallbackMs)) {
                Journal.add((diverged ? "Ролик без полосы прогресса, смотрел " : "Картинка почти не меняется, смотрел ")
                        + watched / 1000 + " с, листаю");
                next();
                return;
            }
            if (watched > 1200 && !shotPending && now - lastShot >= 1000) takeShot();
        } else if (!progressSeen && watched > fallbackMs) {
            Journal.add("Конец не определить, смотрел " + watched / 1000 + " с по таймеру");
            next();
        }
    }

    void triggerEnsureReels() {
        busy = true;
        final String beforeKey = curReelKey;
        new Thread(new Runnable() { public void run() {
            try { ensureReels(); } catch (Throwable ignored) { }
            h.post(new Runnable() { public void run() {
                AccessibilityNodeInfo r = igRoot();
                String afterKey = r != null ? detectReelKey(r) : "";
                // Сбрасываем таймер ролика, только если реально перешли на другой ролик
                if (beforeKey.length() == 0 || (afterKey.length() > 0 && !afterKey.equals(beforeKey))) {
                    resetReel();
                    curReelKey = afterKey;
                }
                busy = false;
            } });
        } }).start();
    }

    /** Случайное «настроение» сессии + дрейф весов ±7%, чтобы каждая сессия была уникальной. */
    void pickSessionMood(long now) {
        int m = rnd.nextInt(100);
        int skip, mid, full;
        String name;
        if (m < 30) {
            // Быстрый скролл / ищу что посмотреть
            skip = 46 + rnd.nextInt(11); // 46..56%
            mid = 24 + rnd.nextInt(9);   // 24..32%
            full = 10 + rnd.nextInt(7);  // 10..16%
            name = "быстрый скролл";
        } else if (m < 75) {
            // Обычный режим (около реальной статистики пользователя с дрейфом)
            skip = 28 + rnd.nextInt(13); // 28..40%
            mid = 23 + rnd.nextInt(11);  // 23..33%
            full = 16 + rnd.nextInt(9);  // 16..24%
            name = "обычный";
        } else {
            // Залип в ленту: меньше скипов, больше досмотров и пересмотров
            skip = 14 + rnd.nextInt(11); // 14..24%
            mid = 22 + rnd.nextInt(10);  // 22..31%
            full = 24 + rnd.nextInt(10); // 24..33%
            name = "залип в ленту";
        }
        moodSkipPct = skip;
        moodMidPct = Math.min(92, skip + mid);
        moodFullPct = Math.min(96, moodMidPct + full);
        nextMoodAt = now + randSec(900, 1800); // смена настроения каждые 15-30 мин
        Journal.add("Настроение сессии: " + name + " (скип " + moodSkipPct + "%, середина "
                + (moodMidPct - moodSkipPct) + "%, досмотр " + (moodFullPct - moodMidPct)
                + "%, пересмотр " + (100 - moodFullPct) + "%)");
    }

    /** Выбор активной руки: ~75% правая, ~25% левая, смена раз в 10-20 мин. */
    void pickHand(long now) {
        rightHand = rnd.nextInt(100) < 75;
        nextHandAt = now + randSec(600, 1200);
    }

    void resetReel() {
        reelNo++;
        reelStart = SystemClock.elapsedRealtime();
        fallbackMs = randSec(p.fbMin(), p.fbMax());
        reelDurationMs = -1;
        curReelKey = "";
        reelLiked = false;
        reelReposted = false;
        reelShared = false;
        reelCommented = false;
        pendingKey = "";
        pendingKeyTicks = 0;
        noButtonsSince = 0;
        // Выбираем профиль для нового ролика с учётом текущего настроения сессии
        int roll = rnd.nextInt(100);
        midSkipRatio = 0f;
        midSkipFallbackMs = 0;
        if (quickSkipStreak > 0) {
            // Продолжаем короткую серию быстрых скипов (до 3-4 подряд)
            quickSkipStreak--;
            earlySkipMs = 2000 + rnd.nextInt(3800);
            rewatchExtraMs = 0;
        } else if (roll < moodSkipPct) {
            // Ранний скип (2.0-6.8 с), иногда серия из 2-4 быстрых скипов
            earlySkipMs = 2000 + rnd.nextInt(4800);
            rewatchExtraMs = 0;
            int sr = rnd.nextInt(100);
            if (sr < 18) quickSkipStreak = 1;
            else if (sr < 26) quickSkipStreak = 2;
            else if (sr < 30) quickSkipStreak = 3;
        } else if (roll < moodMidPct) {
            // Бросить на середине (35-78% длины ролика, или 8-15 с без полосы прогресса)
            earlySkipMs = 0;
            midSkipRatio = 0.35f + rnd.nextFloat() * 0.43f;
            midSkipFallbackMs = 8000 + rnd.nextInt(7000);
            rewatchExtraMs = 0;
        } else if (roll < moodFullPct) {
            // Полный досмотр до конца
            earlySkipMs = 0;
            rewatchExtraMs = 0;
        } else {
            // Пересмотр (залип на второй круг, +4..15 с)
            earlySkipMs = 0;
            rewatchExtraMs = 4000 + rnd.nextInt(11000);
        }
        actionMinWatchMs = 5000 + rnd.nextInt(5500);
        startSigs.clear();
        diverged = false;
        matchStreak = 0;
        prevProgress = -1;
        firstProgress = -1;
        progressSeen = false;
    }

    String detectReelKey(AccessibilityNodeInfo root) {
        if (root == null) return "";
        final int[] wh = screen();
        // Берём имя автора строго внутри текущего экрана (в ViewPager бывают соседние ролики)
        AccessibilityNodeInfo author = find(root, new Match() {
            public boolean ok(AccessibilityNodeInfo x) {
                String id = x.getViewIdResourceName();
                if (id == null || !id.endsWith("/clips_author_username") || !x.isVisibleToUser()) return false;
                Rect b = new Rect();
                x.getBoundsInScreen(b);
                return b.left >= 0 && b.right <= wh[0] && b.top >= 0 && b.bottom <= wh[1];
            }
        });
        String s = author != null ? label(author) : "";
        if (s.length() == 0) {
            AccessibilityNodeInfo media = find(root, new Match() {
                public boolean ok(AccessibilityNodeInfo x) {
                    String id = x.getViewIdResourceName();
                    if (id == null || !id.endsWith("/clips_media_component") || !x.isVisibleToUser()) return false;
                    if (x.getContentDescription() == null || x.getContentDescription().length() == 0) return false;
                    Rect b = new Rect();
                    x.getBoundsInScreen(b);
                    return b.left >= 0 && b.right <= wh[0] && b.top >= 0 && b.bottom <= wh[1];
                }
            });
            if (media != null) s = media.getContentDescription().toString().trim();
        }
        if (s.length() > 120) s = s.substring(0, 120);
        return s;
    }

    static void rememberReel(LinkedHashSet<String> set, String key) {
        if (key == null || key.length() == 0) return;
        set.add(key);
        if (set.size() > 60) {
            java.util.Iterator<String> it = set.iterator();
            if (it.hasNext()) { it.next(); it.remove(); }
        }
    }

    long randSec(int min, int max) {
        if (max < min) max = min;
        return (min + rnd.nextInt(max - min + 1)) * 1000L;
    }

    /** Свайп вверх к следующему рилсу: анатомическая траектория под правый или левый большой палец. */
    void next() {
        swiping = true;
        int[] wh = screen();
        float x1 = rightHand
                ? wh[0] * (0.52f + rnd.nextFloat() * 0.20f)  // правая рука: 52..72%
                : wh[0] * (0.28f + rnd.nextFloat() * 0.20f); // левая рука: 28..48%
        // Большой палец при движении вверх чуть уходит к центру экрана
        float drift = (rightHand ? -1f : 1f) * wh[0] * (0.01f + rnd.nextFloat() * 0.05f);
        float x2 = x1 + drift;
        float y1 = wh[1] * (0.72f + rnd.nextFloat() * 0.10f);
        float y2 = wh[1] * (0.16f + rnd.nextFloat() * 0.12f);
        long dur = 240 + rnd.nextInt(140);
        humanSwipe(x1, y1, x2, y2, dur);
        h.postDelayed(new Runnable() {
            public void run() { swiping = false; resetReel(); }
        }, 1100 + rnd.nextInt(450));
    }

    /** Свайп по плавной квадратичной дуге, выпуклой в сторону активной руки. */
    void humanSwipe(float x1, float y1, float x2, float y2, long dur) {
        float bend = (rightHand ? 1f : -1f) * (15f + rnd.nextFloat() * 24f);
        float cx = (x1 + x2) * 0.5f + bend;
        float cy = (y1 + y2) * 0.5f;
        Path path = new Path();
        path.moveTo(x1, y1);
        path.quadTo(cx, cy, x2, y2);
        gesture(path, 0, dur);
    }

    // ------------------------------------------------------------------ Полоса прогресса

    /** true, если нашли полосу прогресса и ролик дошёл до конца (или начался заново). */
    boolean checkProgress(AccessibilityNodeInfo root) {
        final int[] wh = screen();
        // Сначала ищем именно scrubber (SeekBar ролика в Reels)
        AccessibilityNodeInfo n = find(root, new Match() {
            public boolean ok(AccessibilityNodeInfo x) {
                String id = x.getViewIdResourceName();
                if (id == null || !id.endsWith("/scrubber") || !x.isVisibleToUser()) return false;
                AccessibilityNodeInfo.RangeInfo r = x.getRangeInfo();
                if (r == null || r.getMax() <= r.getMin()) return false;
                Rect b = new Rect();
                x.getBoundsInScreen(b);
                return b.left >= 0 && b.right <= wh[0] && b.top >= 0 && b.bottom <= wh[1];
            }
        });
        boolean isScrubber = (n != null);
        if (n == null) {
            n = find(root, new Match() {
                public boolean ok(AccessibilityNodeInfo x) {
                    AccessibilityNodeInfo.RangeInfo r = x.getRangeInfo();
                    if (r == null || r.getMax() <= r.getMin() || !x.isVisibleToUser()) return false;
                    // В ленте Reels соседние ролики тоже есть в дереве: берём только полосу на экране
                    Rect b = new Rect();
                    x.getBoundsInScreen(b);
                    return b.left >= 0 && b.right <= wh[0] && b.top >= 0 && b.bottom <= wh[1] && b.width() > wh[0] / 3;
                }
            });
        }
        if (n == null) return false;
        AccessibilityNodeInfo.RangeInfo r = n.getRangeInfo();
        float max = r.getMax(), min = r.getMin(), cur = r.getCurrent();
        float v = (cur - min) / (max - min);
        if (max >= 3000f && max <= 600000f) reelDurationMs = (long) max;
        // Доверяем полосе, если это scrubber или если видели, как она растёт с небольшого значения
        if (firstProgress < 0) firstProgress = v;
        if (!progressSeen && ((isScrubber && max >= 3000f) || (firstProgress < 0.9f && v > firstProgress + 0.02f))) {
            progressSeen = true;
            Journal.add("Нашёл полосу прогресса ролика" + (reelDurationMs > 0 ? " (" + (reelDurationMs / 1000) + " с)" : ""));
        }
        long watched = SystemClock.elapsedRealtime() - reelStart;
        boolean nearEnd = v >= 0.96f || (max >= 3000f && (max - cur) <= 900f);
        boolean looped = prevProgress > 0.65f && v < 0.25f;
        boolean ended = progressSeen && watched > 3500 && (nearEnd || looped);
        prevProgress = v;
        return ended;
    }

    // ------------------------------------------------------------------ Сравнение кадров

    void takeShot() {
        shotPending = true;
        lastShot = SystemClock.elapsedRealtime();
        final int myReel = reelNo;
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(), new TakeScreenshotCallback() {
                public void onSuccess(ScreenshotResult res) {
                    shotPending = false;
                    shotFails = 0;
                    try {
                        HardwareBuffer hb = res.getHardwareBuffer();
                        Bitmap hw = Bitmap.wrapHardwareBuffer(hb, res.getColorSpace());
                        Bitmap sw = hw.copy(Bitmap.Config.ARGB_8888, false);
                        hw.recycle();
                        hb.close();
                        int[] sig = signature(sw);
                        sw.recycle();
                        if (running && !busy && !swiping && myReel == reelNo) onFrame(sig);
                    } catch (Throwable t) {
                        Journal.add("Ошибка кадра: " + t);
                    }
                }
                public void onFailure(int code) {
                    shotPending = false;
                    if (++shotFails >= 6) {
                        shotsOk = false;
                        Journal.add("Снимки экрана недоступны (код " + code + "), перехожу на таймер " + p.fbMin() + "–" + p.fbMax() + " с");
                    }
                }
            });
        } catch (Throwable t) {
            shotPending = false;
            shotsOk = false;
            Journal.add("Снимки экрана не поддерживаются: " + t);
        }
    }

    /** Маленький «отпечаток» видео: 12×16 значений яркости из середины экрана (без кнопок и подписи). */
    static int[] signature(Bitmap b) {
        int w = b.getWidth(), hh = b.getHeight();
        int x0 = (int) (w * 0.08), y0 = (int) (hh * 0.16);
        int cw = (int) (w * 0.64), ch = (int) (hh * 0.48);
        Bitmap crop = Bitmap.createBitmap(b, x0, y0, cw, ch);
        Bitmap small = Bitmap.createScaledBitmap(crop, 12, 16, true);
        int[] px = new int[12 * 16];
        small.getPixels(px, 0, 12, 0, 0, 12, 16);
        int[] g = new int[px.length];
        for (int i = 0; i < px.length; i++) {
            int c = px[i];
            g[i] = (Color.red(c) * 3 + Color.green(c) * 6 + Color.blue(c)) / 10;
        }
        if (small != crop) small.recycle();
        crop.recycle();
        return g;
    }

    static float dist(int[] a, int[] b) {
        long s = 0;
        for (int i = 0; i < a.length; i++) s += Math.abs(a[i] - b[i]);
        return s / (float) a.length;
    }

    static float contrast(int[] a) {
        long sum = 0;
        for (int v : a) sum += v;
        float mean = sum / (float) a.length, d = 0;
        for (int v : a) d += Math.abs(v - mean);
        return d / a.length;
    }

    /**
     * Ролики в Reels крутятся по кругу. Запоминаем первые кадры ролика;
     * когда картинка сначала заметно поменялась, а потом снова совпала с началом — ролик закончился.
     */
    void onFrame(int[] sig) {
        long watched = SystemClock.elapsedRealtime() - reelStart;
        if (contrast(sig) < 6) return; // почти однотонный кадр (чёрный экран, загрузка) — не показателен
        if (startSigs.size() < START_FRAMES) { startSigs.add(sig); return; }
        float best = Float.MAX_VALUE;
        for (int[] s : startSigs) best = Math.min(best, dist(sig, s));
        lastDist = best;
        if (best > DIVERGE) diverged = true;
        if (diverged && watched > 7000 && best < MATCH) {
            matchStreak++;
            if (matchStreak >= 2 || best < MATCH / 2) {
                Journal.add("Конец ролика (пошёл повтор), " + watched / 1000 + " с, разница " + Math.round(best));
                next();
            }
        } else {
            matchStreak = 0;
        }
    }

    // ------------------------------------------------------------------ Действия

    void runAction(final String a) {
        busy = true;
        new Thread(new Runnable() {
            public void run() {
                try {
                    if (a.equals("like")) doLike();
                    else if (a.equals("repost")) doRepost();
                    else if (a.equals("readc")) doComments(false);
                    else if (a.equals("writec")) doComments(true);
                    else if (a.equals("share")) doShare();
                    else if (a.equals("dm_react")) doDmReactions();
                } catch (Throwable t) {
                    Journal.add("Ошибка действия: " + t + " @ " + (t.getStackTrace().length > 0 ? t.getStackTrace()[0] : ""));
                } finally {
                    lastActionEnd = SystemClock.elapsedRealtime();
                    busy = false;
                }
            }
        }).start();
    }

    /** Лайк двойным тапом по видео: не лайкает один и тот же ролик дважды. */
    void doLike() {
        if (reelLiked || (curReelKey.length() > 0 && likedReels.contains(curReelKey))) {
            Journal.add("Лайк: этот ролик уже лайкнут, пропускаю");
            return;
        }
        AccessibilityNodeInfo likeBtn = findAll(new Match() {
            public boolean ok(AccessibilityNodeInfo x) {
                String id = x.getViewIdResourceName();
                return id != null && id.endsWith("/like_button") && x.isVisibleToUser();
            }
        });
        if (likeBtn != null) {
            String lb = label(likeBtn);
            if (likeBtn.isSelected() || lb.contains("не нравится") || lb.contains("unlike") || lb.contains("убрать отметку")) {
                reelLiked = true;
                rememberReel(likedReels, curReelKey);
                Journal.add("Лайк: уже стоит, пропускаю");
                return;
            }
        }
        int[] wh = screen();
        float x1 = rightHand
                ? wh[0] * (0.40f + rnd.nextFloat() * 0.26f)
                : wh[0] * (0.34f + rnd.nextFloat() * 0.26f);
        float y1 = wh[1] * (0.34f + rnd.nextFloat() * 0.20f);
        float x2 = x1 + (rnd.nextFloat() - 0.5f) * 28f;
        float y2 = y1 + (rnd.nextFloat() - 0.5f) * 28f;
        long d1 = 30 + rnd.nextInt(35);
        long gap = 90 + rnd.nextInt(80);
        long d2 = 30 + rnd.nextInt(35);
        Path p1 = new Path(); p1.moveTo(x1, y1);
        Path p2 = new Path(); p2.moveTo(x2, y2);
        GestureDescription g = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p1, 0, d1))
                .addStroke(new GestureDescription.StrokeDescription(p2, d1 + gap, d2))
                .build();
        dispatchGesture(g, null, null);
        sleep(700 + rnd.nextInt(350));
        reelLiked = true;
        rememberReel(likedReels, curReelKey);
        Journal.add("❤ Лайк");
    }

    void doRepost() {
        if (reelReposted || (curReelKey.length() > 0 && repostedReels.contains(curReelKey))) {
            Journal.add("Репост: этот ролик уже репостнут, пропускаю");
            return;
        }
        AccessibilityNodeInfo b = findAll(new Match() {
            public boolean ok(AccessibilityNodeInfo x) {
                String s = label(x);
                String id = x.getViewIdResourceName();
                if (id != null && id.contains("count")) return false; // «2763 репостов» — это счётчик, не кнопка
                return x.isVisibleToUser() && !x.isSelected() && (s.equals("репост") || s.equals("repost"));
            }
        });
        if (b == null) { Journal.add("Репост: кнопка не найдена (нажми долго на плавающую кнопку на рилсе — запишу экран для настройки)"); return; }
        tap(b);
        sleep(1500);
        // В некоторых версиях после нажатия появляется окошко подтверждения
        AccessibilityNodeInfo confirm = findAll(new Match() {
            public boolean ok(AccessibilityNodeInfo x) {
                String s = label(x);
                return x.isVisibleToUser() && (s.equals("repost") || s.equals("репостнуть") || s.equals("сделать репост"))
                        && String.valueOf(x.getClassName()).contains("Button");
            }
        });
        if (confirm != null) { click(confirm); sleep(1000); }
        sleep(1500);
        closePopup(null);
        if (shareSheetOpen()) { Journal.add("Репост: открылось «Поделиться», закрываю"); performGlobalAction(GLOBAL_ACTION_BACK); sleep(1200); ensureReels(); return; }
        reelReposted = true;
        rememberReel(repostedReels, curReelKey);
        Journal.add("🔁 Репост");
    }

    /** Отправка текущего рилса случайному другу из списка в настройках. */
    void doShare() {
        if (reelShared || (curReelKey.length() > 0 && sharedReels.contains(curReelKey))) {
            Journal.add("Отправка: этот ролик уже отправлен, пропускаю");
            return;
        }
        List<String> friends = p.friends();
        if (friends.isEmpty()) {
            Journal.add("Отправка: список друзей пуст");
            return;
        }
        int idx = rnd.nextInt(friends.size());
        if (friends.size() > 1 && idx == lastFriendIdx) idx = (idx + 1) % friends.size();
        lastFriendIdx = idx;
        final String friend = friends.get(idx);

        AccessibilityNodeInfo shareBtn = findAll(new Match() {
            public boolean ok(AccessibilityNodeInfo x) {
                String id = x.getViewIdResourceName();
                if (id != null && id.endsWith("/direct_share_button")) return x.isVisibleToUser();
                String s = label(x);
                return x.isVisibleToUser() && (s.equals("поделиться") || s.equals("share"));
            }
        });
        if (shareBtn == null) { Journal.add("Отправка: кнопка «Поделиться» не найдена"); return; }
        click(shareBtn);
        sleep(2200);

        // Сначала ищем друга среди видимых недавних контактов, иначе вводим в поиск
        AccessibilityNodeInfo contact = findContactNode(friend);
        if (contact == null && running) {
            AccessibilityNodeInfo search = findInput();
            if (search != null) {
                click(search);
                sleep(700);
                search = findInput();
                if (search == null) search = findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
                if (search != null) {
                    Bundle args = new Bundle();
                    args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, friend);
                    search.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
                    sleep(2000);
                    contact = findContactNode(friend);
                }
            }
        }

        if (contact == null || !running) {
            Journal.add("Отправка: контакт @" + friend + " не найден");
            closeSheet();
            return;
        }

        // Проверяем, есть ли кнопка «Отправить» на той же строке, иначе выбираем контакт и жмём общую «Отправить»
        Rect cb = new Rect();
        contact.getBoundsInScreen(cb);
        final int cy = cb.centerY();
        AccessibilityNodeInfo rowSend = findAll(new Match() {
            public boolean ok(AccessibilityNodeInfo x) {
                if (!x.isVisibleToUser()) return false;
                String s = label(x);
                if (!s.equals("отправить") && !s.equals("send")) return false;
                Rect r = new Rect();
                x.getBoundsInScreen(r);
                return Math.abs(r.centerY() - cy) < 80;
            }
        });
        if (rowSend != null) {
            click(rowSend);
            sleep(1400);
        } else {
            tap(contact);
            sleep(1200);
            AccessibilityNodeInfo sendBtn = findAll(new Match() {
                public boolean ok(AccessibilityNodeInfo x) {
                    if (!x.isVisibleToUser()) return false;
                    String s = label(x);
                    return s.equals("отправить") || s.equals("send")
                            || s.equals("отправить отдельно") || s.equals("send separately");
                }
            });
            if (sendBtn != null) {
                click(sendBtn);
                sleep(1500);
            } else {
                Journal.add("Отправка: кнопка «Отправить» не найдена для @" + friend);
                closeSheet();
                return;
            }
        }
        reelShared = true;
        rememberReel(sharedReels, curReelKey);
        Journal.add("📤 Отправил рилс @" + friend);
        closeSheet();
    }

    AccessibilityNodeInfo findContactNode(final String username) {
        final String target = username.toLowerCase();
        return findAll(new Match() {
            public boolean ok(AccessibilityNodeInfo x) {
                if (!x.isVisibleToUser()) return false;
                String cls = String.valueOf(x.getClassName());
                if (x.isEditable() || cls.contains("EditText")) return false;
                String s = label(x);
                if (s.equals(target) || s.contains(target)) return true;
                CharSequence t = x.getText();
                if (t != null && t.toString().trim().toLowerCase().contains(target)) return true;
                return false;
            }
        });
    }

    /** Проверка Директа: на каждый новый присланный рилс ставим случайную реакцию 😂 / ❤️ / 🔥. */
    void doDmReactions() {
        AccessibilityNodeInfo dmTab = findAll(new Match() {
            public boolean ok(AccessibilityNodeInfo x) {
                if (!x.isVisibleToUser()) return false;
                String id = x.getViewIdResourceName();
                if (id != null && (id.endsWith("/direct_tab") || id.endsWith("/action_bar_inbox_button"))) return true;
                String s = label(x);
                return s.startsWith("сообщение") || s.startsWith("сообщения") || s.startsWith("direct") || s.startsWith("messenger");
            }
        });
        if (dmTab == null) {
            Journal.add("Директ: кнопка сообщений не найдена");
            return;
        }
        tap(dmTab);
        sleep(2500);

        int reactedTotal = 0;
        int chatsChecked = 0;
        final List<String> visitedChats = new ArrayList<String>();

        while (running && chatsChecked < 3 && !inCall() && igRoot() != null) {
            AccessibilityNodeInfo chatRow = findUnreadReelChat(visitedChats);
            if (chatRow == null) break;
            String rowKey = chatRowSignature(chatRow);
            visitedChats.add(rowKey);
            chatsChecked++;

            tap(chatRow);
            sleep(2300);

            String chatTitle = detectChatTitle();
            if (isThreadDisabled()) {
                Journal.add("Директ (" + chatTitle + "): отправка сообщений/реакций ограничена Instagram");
                performGlobalAction(GLOBAL_ACTION_BACK);
                sleep(1600);
                continue;
            }

            List<AccessibilityNodeInfo> msgs = findIncomingReelMessages();
            for (int i = 0; i < msgs.size() && running && !inCall(); i++) {
                AccessibilityNodeInfo msg = msgs.get(i);
                String msgKey = chatTitle + "|" + cardSignature(msg);
                if (p.isDmReacted(msgKey)) continue;
                if (hasReactionInMessage(msg)) {
                    p.markDmReacted(msgKey);
                    continue;
                }
                // Ставим реакции через один новый рилс, чтобы выглядело естественно
                if (!dmReactNext) {
                    dmReactNext = true;
                    p.markDmReacted(msgKey);
                    Journal.add("Директ (" + chatTitle + "): пропустил рилс (через 1)");
                    continue;
                }
                String used = reactToMessage(msg);
                if (used != null) {
                    dmReactNext = false;
                    p.markDmReacted(msgKey);
                    reactedTotal++;
                    Journal.add("Директ (" + chatTitle + "): реакция " + used);
                }
            }

            // Выходим из чата обратно в список Директа
            performGlobalAction(GLOBAL_ACTION_BACK);
            sleep(1600);
        }

        if (reactedTotal == 0) Journal.add("Директ: новых рилсов для реакции не нашлось");
        ensureReels();
    }

    boolean isThreadDisabled() {
        return findAll(new Match() {
            public boolean ok(AccessibilityNodeInfo x) {
                String id = x.getViewIdResourceName();
                return id != null && id.endsWith("/thread_disabled_title") && x.isVisibleToUser();
            }
        }) != null;
    }

    AccessibilityNodeInfo findUnreadReelChat(final List<String> visited) {
        AccessibilityNodeInfo root = igRoot();
        if (root == null) return null;
        final int[] wh = screen();
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<AccessibilityNodeInfo>();
        q.add(root);
        int seen = 0;
        while (!q.isEmpty() && seen < 2500) {
            AccessibilityNodeInfo n = q.poll();
            seen++;
            if (n == null || !n.isVisibleToUser()) continue;
            String id = n.getViewIdResourceName();
            if (id != null && id.contains("igds_people_cell")) continue; // блок «Аккаунты для подписки»
            Rect r = new Rect();
            n.getBoundsInScreen(r);
            // В swipeable_tab_view_pager соседние вкладки лежат вне экрана по X — берём только на экране
            boolean onScreen = r.left >= 0 && r.right <= wh[0] && r.top > wh[1] * 0.15 && r.bottom < wh[1] * 0.88;
            boolean isRow = onScreen && ((id != null && (id.contains("row_inbox_container") || id.contains("inbox_thread") || id.contains("thread_row")))
                    || (n.isClickable() && r.width() > wh[0] * 0.7 && r.height() >= 100 && r.height() <= 380));
            if (isRow && isUnreadOrReelChatRow(n)) {
                String sig = chatRowSignature(n);
                if (!visited.contains(sig)) return n;
            }
            for (int i = 0; i < n.getChildCount(); i++) {
                AccessibilityNodeInfo c = n.getChild(i);
                if (c != null) q.add(c);
            }
        }
        return null;
    }

    static boolean isUnreadOrReelChatRow(AccessibilityNodeInfo row) {
        StringBuilder sb = new StringBuilder();
        collectText(row, sb, 0);
        String all = sb.toString().toLowerCase();
        if (all.contains("подписаться") || all.contains("рекомендации")) return false;
        return all.contains("не прочитано") || all.contains("непрочитан") || all.contains("unread")
                || all.contains("новых сообщен") || all.contains("новое сообщение") || all.contains("new message")
                || hasChildIdContaining(row, "unread") || hasChildIdContaining(row, "blue_dot");
    }

    static boolean hasChildIdContaining(AccessibilityNodeInfo root, final String part) {
        return find(root, new Match() {
            public boolean ok(AccessibilityNodeInfo x) {
                String id = x.getViewIdResourceName();
                return id != null && id.toLowerCase().contains(part) && x.isVisibleToUser();
            }
        }) != null;
    }

    static void collectText(AccessibilityNodeInfo n, StringBuilder sb, int depth) {
        if (n == null || depth > 8 || sb.length() > 600) return;
        if (n.getContentDescription() != null) sb.append(n.getContentDescription()).append(' ');
        if (n.getText() != null) sb.append(n.getText()).append(' ');
        for (int i = 0; i < n.getChildCount(); i++) collectText(n.getChild(i), sb, depth + 1);
    }

    static String chatRowSignature(AccessibilityNodeInfo row) {
        StringBuilder sb = new StringBuilder();
        collectText(row, sb, 0);
        String s = sb.toString().trim();
        return s.length() > 100 ? s.substring(0, 100) : s;
    }

    String detectChatTitle() {
        AccessibilityNodeInfo t = findAll(new Match() {
            public boolean ok(AccessibilityNodeInfo x) {
                String id = x.getViewIdResourceName();
                return id != null && (id.endsWith("/header_title") || id.endsWith("/thread_title")) && x.isVisibleToUser()
                        && x.getText() != null && x.getText().length() > 0;
            }
        });
        return t != null && t.getText() != null ? t.getText().toString().trim() : "чат";
    }

    /** Входящие сообщения с рилсами в чате: message_content с reel_share_item_view и sender_avatar. */
    List<AccessibilityNodeInfo> findIncomingReelMessages() {
        List<AccessibilityNodeInfo> out = new ArrayList<AccessibilityNodeInfo>();
        AccessibilityNodeInfo root = igRoot();
        if (root == null) return out;
        int[] wh = screen();
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<AccessibilityNodeInfo>();
        q.add(root);
        int seen = 0;
        while (!q.isEmpty() && seen < 2500) {
            AccessibilityNodeInfo n = q.poll();
            seen++;
            if (n == null || !n.isVisibleToUser()) continue;
            String id = n.getViewIdResourceName();
            if (id != null && id.endsWith("/message_content")) {
                AccessibilityNodeInfo reelCard = find(n, new Match() {
                    public boolean ok(AccessibilityNodeInfo x) {
                        String cid = x.getViewIdResourceName();
                        return cid != null && (cid.endsWith("/reel_share_item_view") || cid.endsWith("/message_content_portrait_xma_container"))
                                && x.isVisibleToUser();
                    }
                });
                AccessibilityNodeInfo avatar = find(n, new Match() {
                    public boolean ok(AccessibilityNodeInfo x) {
                        String cid = x.getViewIdResourceName();
                        return cid != null && cid.endsWith("/sender_avatar") && x.isVisibleToUser();
                    }
                });
                if (reelCard != null && avatar != null) {
                    Rect r = new Rect();
                    reelCard.getBoundsInScreen(r);
                    if (r.top > wh[1] * 0.10 && r.bottom < wh[1] * 0.90) {
                        out.add(n);
                    }
                }
                continue;
            }
            for (int i = 0; i < n.getChildCount(); i++) {
                AccessibilityNodeInfo c = n.getChild(i);
                if (c != null) q.add(c);
            }
        }
        return out;
    }

    static String cardSignature(AccessibilityNodeInfo msg) {
        AccessibilityNodeInfo title = find(msg, new Match() {
            public boolean ok(AccessibilityNodeInfo x) {
                String id = x.getViewIdResourceName();
                return id != null && id.endsWith("/title_text") && x.getText() != null && x.getText().length() > 0;
            }
        });
        if (title != null && title.getText() != null) return title.getText().toString().trim();
        StringBuilder sb = new StringBuilder();
        collectText(msg, sb, 0);
        String s = sb.toString().trim();
        return s.length() > 100 ? s.substring(0, 100) : s;
    }

    /** true, если под этим сообщением уже есть хотя бы одна реакция (в контейнере id=reactions есть дети). */
    static boolean hasReactionInMessage(AccessibilityNodeInfo msg) {
        AccessibilityNodeInfo reactions = find(msg, new Match() {
            public boolean ok(AccessibilityNodeInfo x) {
                String id = x.getViewIdResourceName();
                return id != null && id.endsWith("/reactions");
            }
        });
        return reactions != null && reactions.getChildCount() > 0;
    }

    String reactToMessage(AccessibilityNodeInfo msg) {
        AccessibilityNodeInfo card = find(msg, new Match() {
            public boolean ok(AccessibilityNodeInfo x) {
                String id = x.getViewIdResourceName();
                return id != null && (id.endsWith("/reel_share_item_view") || id.endsWith("/message_content_portrait_xma_container"))
                        && x.isVisibleToUser();
            }
        });
        if (card == null) card = msg;
        Rect r = new Rect();
        card.getBoundsInScreen(r);
        float cx = r.exactCenterX(), cy = r.exactCenterY();

        // Если под сообщением есть кнопка reaction_add («Нажмите, чтобы отреагировать смайликом») — жмём её, иначе долгий тап по карточке
        AccessibilityNodeInfo addBtn = find(msg, new Match() {
            public boolean ok(AccessibilityNodeInfo x) {
                String id = x.getViewIdResourceName();
                return id != null && id.endsWith("/reaction_add") && x.isVisibleToUser();
            }
        });
        if (addBtn != null) {
            click(addBtn);
            sleep(1400);
        } else {
            Path lpth = new Path();
            lpth.moveTo(cx, cy);
            gesture(lpth, 0, 750);
            sleep(1400);
        }

        // Пробуем случайный порядок из 😂, ❤️, 🔥 (если выбранный есть на панели — жмём его)
        int start = rnd.nextInt(DM_EMOJIS.length);
        for (int k = 0; k < DM_EMOJIS.length; k++) {
            final String emo = DM_EMOJIS[(start + k) % DM_EMOJIS.length];
            final String alt = "❤️".equals(emo) ? "❤" : emo;
            AccessibilityNodeInfo emoNode = findAll(new Match() {
                public boolean ok(AccessibilityNodeInfo x) {
                    if (!x.isVisibleToUser()) return false;
                    CharSequence t = x.getText();
                    CharSequence d = x.getContentDescription();
                    String ts = t != null ? t.toString() : "";
                    String ds = d != null ? d.toString() : "";
                    return ts.contains(emo) || ds.contains(emo) || ts.contains(alt) || ds.contains(alt);
                }
            });
            if (emoNode != null) {
                click(emoNode);
                sleep(1000);
                return emo;
            }
        }

        // Если панель реакций не видна службе — закрываем контекстное меню и ставим ❤️ двойным тапом
        performGlobalAction(GLOBAL_ACTION_BACK);
        sleep(1000);
        Path p1 = new Path(); p1.moveTo(cx, cy);
        Path p2 = new Path(); p2.moveTo(cx, cy);
        GestureDescription g = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p1, 0, 40))
                .addStroke(new GestureDescription.StrokeDescription(p2, 140, 40))
                .build();
        dispatchGesture(g, null, null);
        sleep(900);
        return "❤️";
    }

    void doComments(boolean write) {
        if (reelCommented && !write) {
            Journal.add("Комменты: в этом ролике уже открывал, пропускаю");
            return;
        }
        int cnt = readCommentCount();
        if (!write && cnt >= 0 && cnt < 8) {
            Journal.add("Комменты: мало (" + cnt + "), пропускаю");
            // Попробуем на другом ролике через 40-90 с, а не через весь интервал
            for (int i = 0; i < Prefs.ACTIONS.length; i++) {
                if ("readc".equals(Prefs.ACTIONS[i])) nextAt[i] = SystemClock.elapsedRealtime() + randSec(40, 90);
            }
            return;
        }
        AccessibilityNodeInfo b = findAll(new Match() {
            public boolean ok(AccessibilityNodeInfo x) {
                String s = label(x);
                String id = x.getViewIdResourceName();
                if (id != null && id.endsWith("/comment_button")) return x.isVisibleToUser();
                return x.isVisibleToUser() && (s.equals("comment") || s.equals("комментарий") || s.equals("комментировать")
                        || s.equals("comments") || s.equals("комментарии"));
            }
        });
        if (b == null) { Journal.add("Комменты: кнопка не найдена"); return; }
        click(b);
        sleep(1300 + rnd.nextInt(400));
        if (!bottomSheetOpen(igRoot()) && reelButtonsVisible() && findInput() == null) { Journal.add("Комменты: окно не открылось"); return; }

        // Сколько скроллов делать в зависимости от числа комментариев
        int maxScrolls = (cnt >= 0 && cnt < 20) ? 2 : (2 + rnd.nextInt(3));
        int doneScrolls = 0;
        for (int i = 0; i < maxScrolls && running; i++) {
            int[] before = captureBottomSig();
            scrollComments(false);
            sleep(700 + rnd.nextInt(350));
            int[] after = captureBottomSig();
            doneScrolls++;
            if (before != null && after != null && dist(before, after) < 4.5f) {
                Journal.add("Комменты: дошёл до конца списка (" + doneScrolls + " скролл.)");
                sleep(400 + rnd.nextInt(500));
                break;
            }
            // Неравномерная пауза: иногда быстро пролистал, иногда зачитался
            long pause = (rnd.nextInt(100) < 35) ? (2200 + rnd.nextInt(1600)) : (850 + rnd.nextInt(950));
            sleep(pause);
            // Иногда (20%) чуть дёргаем вверх — будто перечитал комментарий
            if (i == maxScrolls - 1 && doneScrolls >= 2 && rnd.nextInt(100) < 20 && running) {
                scrollComments(true);
                sleep(900 + rnd.nextInt(900));
            }
        }

        if (write && running) {
            List<String> list = p.comments();
            if (list.isEmpty()) {
                Journal.add("Комментарий: список пуст — впиши тексты в приложении");
            } else {
                int idx = rnd.nextInt(list.size());
                if (list.size() > 1 && idx == lastCommentIdx) idx = (idx + 1) % list.size();
                lastCommentIdx = idx;
                postComment(list.get(idx));
            }
        }
        closeSheet();
        reelCommented = true;
        Journal.add(write ? "💬 Комменты: открыл, полистал, написал" : "💬 Комменты: открыл и полистал (" + doneScrolls + ")");
    }

    /** Считываем счётчик комментариев текущего ролика (-1, если не нашли). */
    int readCommentCount() {
        final int[] wh = screen();
        AccessibilityNodeInfo n = findAll(new Match() {
            public boolean ok(AccessibilityNodeInfo x) {
                String id = x.getViewIdResourceName();
                if (id == null || !id.endsWith("/comment_count") || !x.isVisibleToUser()) return false;
                Rect r = new Rect();
                x.getBoundsInScreen(r);
                return r.left >= 0 && r.right <= wh[0] && r.top >= 0 && r.bottom <= wh[1];
            }
        });
        if (n == null) return -1;
        String s = n.getText() != null ? n.getText().toString() : label(n);
        return parseCount(s);
    }

    static int parseCount(String raw) {
        if (raw == null) return -1;
        String s = raw.trim().toLowerCase().replace('\u00A0', ' ').replace(" ", "");
        if (s.length() == 0) return -1;
        int mult = 1;
        if (s.contains("тыс") || s.contains("k")) mult = 1000;
        else if (s.contains("млн") || s.contains("m")) mult = 1000000;
        StringBuilder num = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= '0' && c <= '9') || c == '.' || c == ',') num.append(c == ',' ? '.' : c);
            else if (num.length() > 0) break;
        }
        if (num.length() == 0) return -1;
        try { return (int) (Double.parseDouble(num.toString()) * mult); } catch (Throwable ignored) { return -1; }
    }

    /** Синхронный мини-отпечаток нижней половины экрана (шторка комментариев), чтобы понять, упёрлись ли в дно. */
    int[] captureBottomSig() {
        if (!shotsOk || Build.VERSION.SDK_INT < 30) return null;
        final int[][] out = new int[1][];
        final CountDownLatch latch = new CountDownLatch(1);
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(), new TakeScreenshotCallback() {
                public void onSuccess(ScreenshotResult res) {
                    try {
                        HardwareBuffer hb = res.getHardwareBuffer();
                        Bitmap hw = Bitmap.wrapHardwareBuffer(hb, res.getColorSpace());
                        Bitmap sw = hw.copy(Bitmap.Config.ARGB_8888, false);
                        hw.recycle();
                        hb.close();
                        int w = sw.getWidth(), hh = sw.getHeight();
                        Bitmap crop = Bitmap.createBitmap(sw, (int) (w * 0.08), (int) (hh * 0.48), (int) (w * 0.84), (int) (hh * 0.36));
                        sw.recycle();
                        Bitmap small = Bitmap.createScaledBitmap(crop, 12, 12, true);
                        int[] px = new int[12 * 12];
                        small.getPixels(px, 0, 12, 0, 0, 12, 12);
                        int[] g = new int[px.length];
                        for (int i = 0; i < px.length; i++) {
                            int c = px[i];
                            g[i] = (Color.red(c) * 3 + Color.green(c) * 6 + Color.blue(c)) / 10;
                        }
                        if (small != crop) small.recycle();
                        crop.recycle();
                        out[0] = g;
                    } catch (Throwable ignored) {
                    } finally {
                        latch.countDown();
                    }
                }
                public void onFailure(int code) { latch.countDown(); }
            });
            latch.await(1500, TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) { }
        return out[0];
    }

    void postComment(String text) {
        AccessibilityNodeInfo in = findInput();
        if (in != null) click(in);
        else {
            // Поле внизу шторки службе не видно — тапаем туда, где оно обычно есть
            int[] wh = screen();
            Path pth = new Path(); pth.moveTo(wh[0] * 0.4f, wh[1] * 0.93f);
            gesture(pth, 0, 60);
        }
        sleep(1500);
        in = findInput();
        if (in == null) in = findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (in == null) { Journal.add("Комментарий: поле ввода пропало"); return; }
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        in.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
        sleep(1500);
        AccessibilityNodeInfo post = findAll(new Match() {
            public boolean ok(AccessibilityNodeInfo x) {
                String s = label(x);
                return x.isVisibleToUser() && (s.equals("post") || s.equals("опубликовать") || s.equals("отправить")
                        || s.equals("send") || s.equals("publish"));
            }
        });
        if (post == null) { Journal.add("Комментарий: кнопка «Опубликовать» не найдена, текст не отправлен"); return; }
        click(post);
        sleep(2000);
        Journal.add("Комментарий отправлен: «" + text + "»");
    }

    void scrollComments(boolean up) {
        // Только жестом: список комментариев не виден службе, а «прокрутить список» может задеть скрытую ленту
        int[] wh = screen();
        float x1 = rightHand
                ? wh[0] * (0.50f + rnd.nextFloat() * 0.20f)
                : wh[0] * (0.30f + rnd.nextFloat() * 0.20f);
        float x2 = x1 + (rightHand ? -1f : 1f) * wh[0] * (0.01f + rnd.nextFloat() * 0.04f);
        float y1, y2;
        if (up) {
            y1 = wh[1] * (0.52f + rnd.nextFloat() * 0.08f);
            y2 = wh[1] * (0.72f + rnd.nextFloat() * 0.08f);
        } else {
            y1 = wh[1] * (0.76f + rnd.nextFloat() * 0.08f);
            y2 = wh[1] * (0.42f + rnd.nextFloat() * 0.12f);
        }
        humanSwipe(x1, y1, x2, y2, 220 + rnd.nextInt(150));
    }

    /** Окошки Instagram вроде «Вы сделали репост…»: жмём «Закрыть» (никогда не «Отменить»). */
    boolean closePopup(AccessibilityNodeInfo root) {
        AccessibilityNodeInfo b = findAll(new Match() {
            public boolean ok(AccessibilityNodeInfo x) {
                String id = x.getViewIdResourceName();
                return id != null && id.endsWith("/igds_headline_primary_action_button") && x.isVisibleToUser()
                        && "закрыть".equals(label(x)) ;
            }
        });
        if (b == null) return false;
        click(b);
        Journal.add("Закрыл окошко Instagram");
        return true;
    }

    void closeSheet() {
        // 1) Сначала ищем системную кнопку закрытия шторки Instagram (background_dimmer desc="Закрыть") —
        //    она закрывает шторку за 1 клик и никогда не выкидывает из Reels!
        AccessibilityNodeInfo dimmer = findAll(new Match() {
            public boolean ok(AccessibilityNodeInfo x) {
                String id = x.getViewIdResourceName();
                return id != null && id.endsWith("/background_dimmer") && x.isVisibleToUser();
            }
        });
        if (dimmer != null) {
            click(dimmer);
            sleep(1100);
            if (!bottomSheetOpen(igRoot())) return; // шторка закрылась — НЕ жмём лишний BACK!
        }
        // 2) Запасной вариант: Назад (только пока шторка реально открыта или кнопок ролика нет, и только на вкладке Reels)
        for (int i = 0; i < 2; i++) {
            AccessibilityNodeInfo r = igRoot();
            if (r == null) return;
            boolean hasSheet = bottomSheetOpen(r);
            if (!hasSheet && reelButtonsVisible(r)) return;
            if (!hasSheet && !isTabSelected(r, "/clips_tab")) return; // уже ушли с вкладки Reels — стоп BACK!
            performGlobalAction(GLOBAL_ACTION_BACK);
            sleep(1200);
        }
        AccessibilityNodeInfo rEnd = igRoot();
        if (rEnd == null || (!bottomSheetOpen(rEnd) && reelButtonsVisible(rEnd))) return;
        // 3) Смахиваем шторку вниз
        int[] wh = screen();
        Path path = new Path();
        path.moveTo(wh[0] * 0.5f, wh[1] * 0.40f);
        path.lineTo(wh[0] * 0.5f, wh[1] * 0.95f);
        gesture(path, 0, 350);
        sleep(1200);
        AccessibilityNodeInfo rAfter = igRoot();
        if (rAfter != null && (bottomSheetOpen(rAfter) || !reelButtonsVisible(rAfter)))
            Journal.add("Комменты: не получилось закрыть шторку");
    }

    /** Открыта нижняя шторка Instagram (комментарии, меню, репост и т.п.). */
    boolean bottomSheetOpen(AccessibilityNodeInfo r) {
        if (r == null) return false;
        return find(r, new Match() {
            public boolean ok(AccessibilityNodeInfo x) {
                if (!x.isVisibleToUser()) return false;
                String id = x.getViewIdResourceName();
                return id != null && (id.endsWith("/comment_overswipe_dismiss_container")
                        || id.endsWith("/layout_comment_thread_edittext_multiline")
                        || id.endsWith("/background_dimmer")
                        || id.endsWith("/bottom_sheet_drag_handle_prism"));
            }
        }) != null;
    }

    /** Видны кнопки текущего ролика строго в пределах экрана (соседние вкладки ViewPager игнорируем). */
    boolean reelButtonsVisible() {
        return reelButtonsVisible(igRoot());
    }

    boolean reelButtonsVisible(AccessibilityNodeInfo r) {
        if (r == null) return false;
        final int[] wh = screen();
        return find(r, new Match() {
            public boolean ok(AccessibilityNodeInfo x) {
                String id = x.getViewIdResourceName();
                if (id == null || !(id.endsWith("/comment_button") || id.endsWith("/like_button")) || !x.isVisibleToUser())
                    return false;
                Rect b = new Rect();
                x.getBoundsInScreen(b);
                return b.right > 0 && b.left < wh[0] && b.bottom > 0 && b.top < wh[1];
            }
        }) != null;
    }

    boolean pagerVisible() {
        return pagerVisible(igRoot());
    }

    boolean pagerVisible(AccessibilityNodeInfo r) {
        if (r == null) return false;
        final int[] wh = screen();
        return find(r, new Match() {
            public boolean ok(AccessibilityNodeInfo x) {
                String id = x.getViewIdResourceName();
                if (id == null || !id.endsWith("/clips_viewer_view_pager") || !x.isVisibleToUser()) return false;
                Rect b = new Rect();
                x.getBoundsInScreen(b);
                return b.right > 0 && b.left < wh[0];
            }
        }) != null;
    }

    boolean inReels() {
        AccessibilityNodeInfo r = igRoot();
        return r != null && pagerVisible(r) && reelButtonsVisible(r) && !bottomSheetOpen(r) && !shareSheetOpen();
    }

    boolean shareSheetOpen() {
        return findAll(new Match() {
            public boolean ok(AccessibilityNodeInfo x) {
                String s = label(x);
                return x.isVisibleToUser() && (s.equals("копировать") || s.equals("копировать ссылку") || s.equals("copy link") || s.equals("whatsapp"));
            }
        }) != null;
    }

    long lastEnsure;

    /** Если ушли из Reels или открыта шторка поверх Reels — возвращаемся. Instagram сами не открываем (вдруг звонок). */
    void ensureReels() {
        lastEnsure = SystemClock.elapsedRealtime();
        for (int attempt = 0; attempt < 3; attempt++) {
            if (inReels() || inCall()) return;
            AccessibilityNodeInfo r = igRoot();
            if (r == null) return; // Instagram не на экране: просто ждём
            if (closePopup(r)) { sleep(1000); continue; }
            if (bottomSheetOpen(r)) { Journal.add("Закрываю открытую шторку"); closeSheet(); continue; }
            if (shareSheetOpen()) { performGlobalAction(GLOBAL_ACTION_BACK); sleep(1300); continue; }
            AccessibilityNodeInfo tab = find(r, new Match() {
                public boolean ok(AccessibilityNodeInfo x) {
                    String id = x.getViewIdResourceName();
                    return id != null && id.endsWith("/clips_tab");
                }
            });
            if (tab != null && !tab.isSelected()) {
                Journal.add("Возвращаюсь во вкладку Reels");
                tap(tab);
                sleep(2500);
                continue;
            }
            if (tab != null && tab.isSelected() && !reelButtonsVisible(r)) {
                // Вкладка Reels выбрана, но кнопок ролика нет -> открыта шторка комментариев или меню
                Journal.add("Закрываю шторку поверх Reels");
                closeSheet();
                continue;
            }
            if (tab == null) {
                // Вложенный экран внутри Instagram (например, чат Директа): аккуратно жмём Назад
                performGlobalAction(GLOBAL_ACTION_BACK);
                sleep(1500);
                continue;
            }
            return;
        }
    }

    AccessibilityNodeInfo findInput() {
        return findAll(new Match() {
            public boolean ok(AccessibilityNodeInfo x) {
                return x.isVisibleToUser() && (x.isEditable() || String.valueOf(x.getClassName()).contains("EditText"));
            }
        });
    }

    // ------------------------------------------------------------------ Помощники

    interface Match { boolean ok(AccessibilityNodeInfo x); }

    static String label(AccessibilityNodeInfo x) {
        CharSequence d = x.getContentDescription();
        CharSequence t = x.getText();
        String s = d != null && d.length() > 0 ? d.toString() : (t != null ? t.toString() : "");
        return s.trim().toLowerCase();
    }

    static AccessibilityNodeInfo find(AccessibilityNodeInfo root, Match m) {
        if (root == null) return null;
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<AccessibilityNodeInfo>();
        q.add(root);
        int seen = 0;
        while (!q.isEmpty() && seen < 2500) {
            AccessibilityNodeInfo n = q.poll();
            seen++;
            if (n == null) continue;
            if (m.ok(n)) return n;
            for (int i = 0; i < n.getChildCount(); i++) { AccessibilityNodeInfo c = n.getChild(i); if (c != null) q.add(c); }
        }
        return null;
    }

    /** Ищем во всех окнах Instagram (окно комментариев может быть отдельным). */
    AccessibilityNodeInfo findAll(Match m) {
        try {
            for (AccessibilityWindowInfo w : getWindows()) {
                AccessibilityNodeInfo r = w.getRoot();
                if (r == null || r.getPackageName() == null || !IG.contentEquals(r.getPackageName())) continue;
                AccessibilityNodeInfo n = find(r, m);
                if (n != null) return n;
            }
        } catch (Throwable ignored) { }
        return find(getRootInActiveWindow(), m);
    }

    /** Тап по центру самого элемента (не по родителю). */
    void tap(AccessibilityNodeInfo n) {
        android.graphics.Rect r = new android.graphics.Rect();
        n.getBoundsInScreen(r);
        Path path = new Path();
        path.moveTo(r.exactCenterX(), r.exactCenterY());
        gesture(path, 0, 60);
    }

    void click(AccessibilityNodeInfo n) {
        AccessibilityNodeInfo c = n;
        while (c != null && !c.isClickable()) c = c.getParent();
        if (c != null && c.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return;
        // Не нажимается программно — тапаем по координатам
        android.graphics.Rect r = new android.graphics.Rect();
        n.getBoundsInScreen(r);
        Path path = new Path();
        path.moveTo(r.exactCenterX(), r.exactCenterY());
        gesture(path, 0, 60);
    }

    void gesture(Path path, long start, long dur) {
        dispatchGesture(new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, start, dur)).build(), null, null);
    }

    int[] screen() {
        DisplayMetrics dm = new DisplayMetrics();
        wm.getDefaultDisplay().getRealMetrics(dm);
        return new int[]{dm.widthPixels, dm.heightPixels};
    }

    static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }

    /** Долгое нажатие на плавающую кнопку: записываем, что видно на экране, чтобы настроить поиск кнопок. */
    void dumpScreen() {
        StringBuilder b = new StringBuilder();
        b.append("Android ").append(Build.VERSION.RELEASE).append(", ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(", снимки: ").append(shotsOk).append(", последняя разница кадров: ").append(lastDist).append('\n');
        try {
            for (AccessibilityWindowInfo w : getWindows()) {
                AccessibilityNodeInfo r = w.getRoot();
                if (r == null) continue;
                b.append("== окно ").append(r.getPackageName()).append('\n');
                dumpNode(r, 0, b);
            }
        } catch (Throwable t) { b.append(t); }
        String s = b.toString();
        if (s.length() > 60000) s = s.substring(0, 60000);
        Journal.lastDump = s;
        try {
            File dir = getExternalFilesDir(null);
            if (dir != null) {
                FileOutputStream fos = new FileOutputStream(new File(dir, "last_dump.txt"));
                fos.write(("=== Журнал ===\n" + Journal.tail(120) + "\n=== Экран ===\n" + s).getBytes("UTF-8"));
                fos.close();
            }
        } catch (Throwable ignored) { }
        for (int i = 0; i < s.length(); i += 3000)
            android.util.Log.i("ReelPilotDump", s.substring(i, Math.min(s.length(), i + 3000)));
        Journal.add("Экран записан (" + s.length() + " символов). Открой приложение → «Скопировать отчёт».");
        if (dumpBtn != null) {
            dumpBtn.setText("✅");
            h.postDelayed(new Runnable() {
                public void run() { if (dumpBtn != null) dumpBtn.setText("📷"); }
            }, 1500);
        }
        Toast.makeText(this, "Экран записан", Toast.LENGTH_SHORT).show();
    }

    static void dumpNode(AccessibilityNodeInfo n, int depth, StringBuilder b) {
        if (n == null || depth > 40 || b.length() > 60000) return;
        for (int i = 0; i < depth; i++) b.append(' ');
        String cls = String.valueOf(n.getClassName());
        b.append(cls.substring(cls.lastIndexOf('.') + 1));
        if (n.getViewIdResourceName() != null) b.append(" id=").append(n.getViewIdResourceName().replace("com.instagram.android:id/", ""));
        if (n.getContentDescription() != null) b.append(" desc=\"").append(n.getContentDescription()).append('"');
        if (n.getText() != null) b.append(" text=\"").append(n.getText()).append('"');
        if (n.isClickable()) b.append(" [click]");
        if (n.isScrollable()) b.append(" [scroll]");
        if (n.isSelected()) b.append(" [selected]");
        if (n.getRangeInfo() != null) b.append(" range=").append(n.getRangeInfo().getCurrent()).append('/').append(n.getRangeInfo().getMax());
        b.append('\n');
        for (int i = 0; i < n.getChildCount(); i++) dumpNode(n.getChild(i), depth + 1, b);
    }
}
