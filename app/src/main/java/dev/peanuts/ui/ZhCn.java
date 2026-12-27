package dev.peanuts.ui;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.os.Bundle;
import android.text.Spanned;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.widget.EditText;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Full Simplified Chinese UI localization layer for Peanuts Native.
 * Loads compiled translation rules from assets/zh_cn.tsv (exact, printf-format, prefix, suffix, infix)
 * and automatically watches Activity and Dialog windows so every screen is localized cleanly
 * without modifying config keys, paths, proper nouns, or user-editable text fields.
 */
public final class ZhCn {
    private ZhCn() {}

    private static final class Pair {
        final String en, zh;
        Pair(String en, String zh) { this.en = en; this.zh = zh; }
    }

    private static final class FmtRule {
        final Pattern pattern;
        final String zhTemplate;
        final int[] groupMap; // 1-based group index in regex for each placeholder in zhTemplate
        final String[] parts; // literal segments of zhTemplate around placeholders
        FmtRule(Pattern pattern, String zhTemplate, int[] groupMap, String[] parts) {
            this.pattern = pattern; this.zhTemplate = zhTemplate; this.groupMap = groupMap; this.parts = parts;
        }
    }

    private static volatile boolean loaded = false;
    private static final Map<String, String> EXACT = new HashMap<>(4096);
    private static final List<FmtRule> FORMATS = new ArrayList<>(64);
    private static final List<Pair> PREFIXES = new ArrayList<>(512);
    private static final List<Pair> SUFFIXES = new ArrayList<>(512);
    private static final List<Pair> INFIXES = new ArrayList<>(256);
    private static final ConcurrentHashMap<String, String> CACHE = new ConcurrentHashMap<>(2048);

    // Main-thread tracking to avoid redundant scans or duplicate window listeners
    private static final WeakHashMap<View, Boolean> WATCHED = new WeakHashMap<>();
    private static final WeakHashMap<TextView, CharSequence> LAST_TEXT = new WeakHashMap<>();
    private static final WeakHashMap<TextView, CharSequence> LAST_HINT = new WeakHashMap<>();

    public static synchronized void init(Context ctx) {
        if (loaded || ctx == null) return;
        loaded = true;
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(ctx.getAssets().open("zh_cn.tsv"), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isEmpty() || line.charAt(0) == '#') continue;
                int t1 = line.indexOf('\t');
                if (t1 < 0) continue;
                int t2 = line.indexOf('\t', t1 + 1);
                if (t2 < 0) continue;
                String kind = line.substring(0, t1);
                String en = unescape(line.substring(t1 + 1, t2));
                String zh = unescape(line.substring(t2 + 1));
                if (en.isEmpty() || zh.isEmpty() || en.equals(zh)) continue;
                switch (kind) {
                    case "E":
                        EXACT.put(en, zh);
                        break;
                    case "F": {
                        FmtRule r = compileFmt(en, zh);
                        if (r != null) FORMATS.add(r);
                        break;
                    }
                    case "P":
                        PREFIXES.add(new Pair(en, zh));
                        break;
                    case "X":
                        SUFFIXES.add(new Pair(en, zh));
                        break;
                    case "I":
                        if (en.trim().length() >= 7) INFIXES.add(new Pair(en, zh));
                        break;
                }
            }
            Collections.sort(PREFIXES, (a, b) -> Integer.compare(b.en.length(), a.en.length()));
            Collections.sort(SUFFIXES, (a, b) -> Integer.compare(b.en.length(), a.en.length()));
            Collections.sort(INFIXES, (a, b) -> Integer.compare(b.en.length(), a.en.length()));
        } catch (Throwable ignored) {
            // Fallback gracefully if asset is unavailable in unit tests
        }
        CACHE.clear();
    }

    public static void install(Application app) {
        if (app == null) return;
        init(app);
        app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override public void onActivityCreated(Activity a, Bundle b) { init(a); }
            @Override public void onActivityStarted(Activity a) { watchWindow(a.getWindow()); }
            @Override public void onActivityResumed(Activity a) { watchWindow(a.getWindow()); }
            @Override public void onActivityPaused(Activity a) {}
            @Override public void onActivityStopped(Activity a) {}
            @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
            @Override public void onActivityDestroyed(Activity a) {}
        });
    }

    public static void watchWindow(Window w) {
        if (w == null) return;
        View decor = w.getDecorView();
        if (decor == null) return;
        init(decor.getContext());
        translateTree(decor);
        if (WATCHED.containsKey(decor)) return;
        WATCHED.put(decor, Boolean.TRUE);
        WeakReference<View> ref = new WeakReference<>(decor);
        final boolean[] pending = { false };
        decor.getViewTreeObserver().addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener() {
            @Override public void onGlobalLayout() {
                if (pending[0]) return;
                View v = ref.get();
                if (v == null) return;
                pending[0] = true;
                v.postOnAnimation(() -> {
                    pending[0] = false;
                    View cur = ref.get();
                    if (cur != null) translateTree(cur);
                });
            }
        });
    }

    public static void translateTree(View v) {
        if (v == null || v.getVisibility() == View.GONE) return;
        if (v instanceof TextView) {
            TextView tv = (TextView) v;
            CharSequence hint = tv.getHint();
            if (hint != null && hint.length() > 0 && hint != LAST_HINT.get(tv)) {
                CharSequence trHint = tr(hint);
                LAST_HINT.put(tv, trHint);
                if (!trHint.equals(hint)) tv.setHint(trHint);
            }
            if (!(tv instanceof EditText)) {
                CharSequence cur = tv.getText();
                if (cur != null && cur.length() > 0 && cur != LAST_TEXT.get(tv)) {
                    CharSequence trText = tr(cur);
                    LAST_TEXT.put(tv, trText);
                    if (!trText.equals(cur)) tv.setText(trText);
                }
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            int n = vg.getChildCount();
            for (int i = 0; i < n; i++) translateTree(vg.getChildAt(i));
        }
    }

    private static String unescape(String s) {
        if (s.indexOf('\\') < 0) return s;
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                if (n == 'n') sb.append('\n');
                else if (n == 'r') sb.append('\r');
                else if (n == 't') sb.append('\t');
                else if (n == '\\') sb.append('\\');
                else { sb.append('\\'); sb.append(n); }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static final Pattern PRINTF_SPEC = Pattern.compile("%(?:(\\d+)\\$)?[-+# 0,(]*\\d*(?:\\.\\d+)?([sdxfu%])");

    private static FmtRule compileFmt(String en, String zh) {
        try {
            Matcher m = PRINTF_SPEC.matcher(en);
            StringBuilder re = new StringBuilder("^");
            int last = 0;
            int argIndex = 0;
            List<Integer> enArgOrder = new ArrayList<>();
            while (m.find()) {
                re.append(Pattern.quote(en.substring(last, m.start())));
                String pos = m.group(1);
                String conv = m.group(2);
                if ("%".equals(conv)) {
                    re.append("%");
                } else {
                    int idx = pos != null ? Integer.parseInt(pos) : (++argIndex);
                    enArgOrder.add(idx);
                    if ("d".equals(conv) || "u".equals(conv)) re.append("(-?\\d+)");
                    else if ("f".equals(conv)) re.append("(-?\\d+(?:\\.\\d+)?)");
                    else if ("x".equals(conv)) re.append("([0-9a-fA-F]+)");
                    else re.append("(.+?)");
                }
                last = m.end();
            }
            if (enArgOrder.isEmpty()) return null;
            re.append(Pattern.quote(en.substring(last))).append("$");

            // Parse zh template placeholders
            Matcher zm = PRINTF_SPEC.matcher(zh);
            List<String> parts = new ArrayList<>();
            List<Integer> gmap = new ArrayList<>();
            int zlast = 0;
            int zarg = 0;
            while (zm.find()) {
                parts.add(zh.substring(zlast, zm.start()));
                String pos = zm.group(1);
                String conv = zm.group(2);
                if ("%".equals(conv)) {
                    parts.set(parts.size() - 1, parts.get(parts.size() - 1) + "%");
                } else {
                    int idx = pos != null ? Integer.parseInt(pos) : (++zarg);
                    int regexGroup = enArgOrder.indexOf(idx) + 1;
                    if (regexGroup <= 0) return null;
                    gmap.add(regexGroup);
                }
                zlast = zm.end();
            }
            parts.add(zh.substring(zlast));
            int[] gm = new int[gmap.size()];
            for (int i = 0; i < gm.length; i++) gm[i] = gmap.get(i);
            return new FmtRule(Pattern.compile(re.toString(), Pattern.DOTALL), zh, gm, parts.toArray(new String[0]));
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean hasAsciiLetter(CharSequence cs) {
        int n = cs.length();
        for (int i = 0; i < n; i++) {
            char c = cs.charAt(i);
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')) return true;
        }
        return false;
    }

    public static CharSequence tr(CharSequence cs) {
        if (cs == null || cs.length() == 0) return cs;
        if (cs instanceof Spanned) {
            String raw = cs.toString();
            if (!hasAsciiLetter(raw)) return cs;
            String t = trStr(raw);
            return t.equals(raw) ? cs : t;
        }
        String raw = cs.toString();
        if (!hasAsciiLetter(raw)) return cs;
        return trStr(raw);
    }

    public static String trStr(String s) {
        if (s == null || s.isEmpty() || !hasAsciiLetter(s)) return s;
        String cached = CACHE.get(s);
        if (cached != null) return cached;
        String res = trCore(s, 0);
        if (CACHE.size() < 8192) CACHE.put(s, res);
        return res;
    }

    private static final String[] SEPS = { "  ·  ", " · ", " › " };

    public static CharSequence[] trArray(CharSequence[] items) {
        if (items == null) return null;
        CharSequence[] out = new CharSequence[items.length];
        for (int i = 0; i < items.length; i++) out[i] = tr(items[i]);
        return out;
    }

    public static String[] trArray(String[] items) {
        if (items == null) return null;
        String[] out = new String[items.length];
        for (int i = 0; i < items.length; i++) out[i] = trStr(items[i]);
        return out;
    }

    private static String trCore(String s, int depth) {
        if (s == null || s.isEmpty() || depth > 4 || !hasAsciiLetter(s)) return s;

        // 1. Direct exact hit
        String exact = EXACT.get(s);
        if (exact != null) return exact;

        // 2. Preserve status dot / bullet / whitespace wrappers
        if (s.startsWith("●  ")) {
            String inner = trCore(s.substring(3), depth + 1);
            return inner.equals(s.substring(3)) ? s : "●  " + inner;
        }
        if (s.startsWith("• ")) {
            String inner = trCore(s.substring(2), depth + 1);
            return inner.equals(s.substring(2)) ? s : "• " + inner;
        }

        // Trim leading/trailing whitespace check against EXACT
        String trimmed = s.trim();
        if (!trimmed.equals(s) && !trimmed.isEmpty()) {
            String te = EXACT.get(trimmed);
            if (te != null) {
                int start = s.indexOf(trimmed);
                return s.substring(0, start) + te + s.substring(start + trimmed.length());
            }
        }

        // 3. Format template rules
        for (int i = 0; i < FORMATS.size(); i++) {
            FmtRule r = FORMATS.get(i);
            Matcher m = r.pattern.matcher(s);
            if (m.matches()) {
                StringBuilder sb = new StringBuilder();
                for (int k = 0; k < r.groupMap.length; k++) {
                    sb.append(r.parts[k]);
                    String g = m.group(r.groupMap[k]);
                    if (g != null) {
                        String gt = EXACT.get(g);
                        sb.append(gt != null ? gt : g);
                    }
                }
                sb.append(r.parts[r.parts.length - 1]);
                return sb.toString();
            }
        }

        // 4. Multi-line split
        if (s.indexOf('\n') >= 0) {
            String[] lines = s.split("\n", -1);
            boolean changed = false;
            StringBuilder sb = new StringBuilder(s.length());
            for (int i = 0; i < lines.length; i++) {
                if (i > 0) sb.append('\n');
                String trLine = trCore(lines[i], depth + 1);
                if (!trLine.equals(lines[i])) changed = true;
                sb.append(trLine);
            }
            if (changed) return sb.toString();
        }

        // 5. Separator splits ("  ·  ", " · ", " › ")
        for (String sep : SEPS) {
            if (s.contains(sep)) {
                String[] parts = s.split(Pattern.quote(sep), -1);
                boolean changed = false;
                StringBuilder sb = new StringBuilder(s.length());
                for (int i = 0; i < parts.length; i++) {
                    if (i > 0) sb.append(sep);
                    String tp = trCore(parts[i], depth + 1);
                    if (!tp.equals(parts[i])) changed = true;
                    sb.append(tp);
                }
                if (changed) return sb.toString();
            }
        }

        // 6. Prefix rules (longest first)
        for (int i = 0; i < PREFIXES.size(); i++) {
            Pair p = PREFIXES.get(i);
            if (s.startsWith(p.en)) {
                String rest = s.substring(p.en.length());
                return p.zh + (rest.isEmpty() ? "" : trCore(rest, depth + 1));
            }
        }

        // 7. Suffix rules (longest first)
        for (int i = 0; i < SUFFIXES.size(); i++) {
            Pair x = SUFFIXES.get(i);
            if (s.endsWith(x.en)) {
                String head = s.substring(0, s.length() - x.en.length());
                return (head.isEmpty() ? "" : trCore(head, depth + 1)) + x.zh;
            }
        }

        // 8. Infix clause rules (longest first, >= 7 chars)
        for (int i = 0; i < INFIXES.size(); i++) {
            Pair inf = INFIXES.get(i);
            int idx = s.indexOf(inf.en);
            if (idx >= 0) {
                String left = s.substring(0, idx);
                String right = s.substring(idx + inf.en.length());
                return (left.isEmpty() ? "" : trCore(left, depth + 1))
                        + inf.zh
                        + (right.isEmpty() ? "" : trCore(right, depth + 1));
            }
        }

        // 9. Common built-in numeric/unit patterns
        String fb = trUnits(s);
        if (!fb.equals(s)) return fb;

        return s;
    }

    private static String trUnits(String s) {
        if (s.endsWith(" games")) return s.substring(0, s.length() - 6) + " 款游戏";
        if (s.endsWith(" game")) return s.substring(0, s.length() - 5) + " 款游戏";
        if (s.endsWith(" mods")) return s.substring(0, s.length() - 5) + " 个 Mod";
        if (s.endsWith(" mod")) return s.substring(0, s.length() - 4) + " 个 Mod";
        if (s.endsWith(" files")) return s.substring(0, s.length() - 6) + " 个文件";
        if (s.endsWith(" file")) return s.substring(0, s.length() - 5) + " 个文件";
        if (s.endsWith(" folders")) return s.substring(0, s.length() - 8) + " 个文件夹";
        if (s.endsWith(" folder")) return s.substring(0, s.length() - 7) + " 个文件夹";
        if (s.endsWith(" kits")) return s.substring(0, s.length() - 5) + " 个构建套件";
        if (s.endsWith(" kit")) return s.substring(0, s.length() - 4) + " 个构建套件";
        if (s.endsWith(" shaders")) return s.substring(0, s.length() - 8) + " 个着色器";
        if (s.endsWith(" seconds")) return s.substring(0, s.length() - 8) + " 秒";
        if (s.endsWith(" second")) return s.substring(0, s.length() - 7) + " 秒";
        if (s.endsWith(" minutes")) return s.substring(0, s.length() - 8) + " 分钟";
        if (s.endsWith(" minute")) return s.substring(0, s.length() - 7) + " 分钟";
        if (s.endsWith(" min ago")) return s.substring(0, s.length() - 8) + " 分钟前";
        if (s.endsWith(" hours ago")) return s.substring(0, s.length() - 10) + " 小时前";
        if (s.endsWith(" days ago")) return s.substring(0, s.length() - 9) + " 天前";
        if (s.endsWith(" players")) return s.substring(0, s.length() - 8) + " 名玩家";
        if (s.endsWith(" player")) return s.substring(0, s.length() - 7) + " 名玩家";
        if (s.endsWith(" cheats")) return s.substring(0, s.length() - 7) + " 项金手指";
        if (s.endsWith(" cheat")) return s.substring(0, s.length() - 6) + " 项金手指";
        if (s.endsWith(" updates")) return s.substring(0, s.length() - 8) + " 个更新";
        if (s.endsWith(" enabled")) return s.substring(0, s.length() - 8) + " 个已启用";
        if (s.endsWith(" selected")) return s.substring(0, s.length() - 9) + " 个已选择";
        if (s.endsWith(" installed")) return s.substring(0, s.length() - 10) + " 个已安装";
        if (s.endsWith(" ready")) return s.substring(0, s.length() - 6) + " 个已就绪";
        if (s.endsWith(" (default)")) return trStr(s.substring(0, s.length() - 10)) + "（默认）";
        if (s.endsWith(" (recommended)")) return trStr(s.substring(0, s.length() - 14)) + "（推荐）";
        if (s.endsWith(" (beta)")) return trStr(s.substring(0, s.length() - 7)) + "（测试版）";
        return s;
    }
}
