package app.filemanager;

import android.graphics.Color;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.format.Formatter;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.MimeTypeMap;
import android.widget.BaseAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import java.io.File;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Callable;

/** 一欄檔案清單：首頁、資料夾、或搜尋／分類結果。 */
final class Pane {
    static final int HOME = 0, DIR = 1, LIST = 2;

    static final class Entry {
        File f;          // 首頁捷徑為 null
        Runnable action; // 首頁捷徑用
        String icon, name, sub;
        boolean dir;
        long size, time;
    }

    private static final class State {
        final int mode; final File dir; final String title; final Callable<List<File>> src; final boolean search;
        State(int m, File d, String t, Callable<List<File>> s, boolean q) { mode = m; dir = d; title = t; src = s; search = q; }
    }

    private final MainActivity a;
    final LinearLayout view;
    final TextView header;
    final ListView list;
    final List<Entry> entries = new ArrayList<>();
    final Set<File> selected = new LinkedHashSet<>();
    private final Deque<State> history = new ArrayDeque<>();
    private State st = new State(HOME, null, null, null, false);
    private int gen;
    private final BaseAdapter adapter;

    Pane(MainActivity a) {
        this.a = a;
        header = new TextView(a);
        int pad = dp(12);
        header.setPadding(pad, pad / 2, pad, pad / 2);
        header.setTextSize(14);
        header.setSingleLine(true);
        header.setOnClickListener(v -> { a.setActive(this); up(); });
        list = new ListView(a);
        list.setFastScrollEnabled(true);
        adapter = new BaseAdapter() {
            public int getCount() { return entries.size(); }
            public Object getItem(int i) { return entries.get(i); }
            public long getItemId(int i) { return i; }
            public View getView(int i, View v, ViewGroup parent) { return row(entries.get(i), v); }
        };
        list.setAdapter(adapter);
        list.setOnItemClickListener((p, v, i, id) -> { a.setActive(this); click(entries.get(i)); });
        list.setOnItemLongClickListener((p, v, i, id) -> {
            a.setActive(this);
            Entry e = entries.get(i);
            if (e.f != null) toggle(e.f);
            return true;
        });
        view = new LinearLayout(a);
        view.setOrientation(LinearLayout.VERTICAL);
        view.addView(header, new LinearLayout.LayoutParams(-1, -2));
        view.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
    }

    int mode() { return st.mode; }
    File dir() { return st.mode == DIR ? st.dir : null; }
    boolean isSearch() { return st.search; }

    // ---- 導覽 ----

    private void go(State s) {
        if (!(st.search && s.search)) history.push(st); // 連續打字的搜尋只算一頁
        st = s;
        selected.clear();
        load(true);
    }

    void openDir(File d) { go(new State(DIR, d, null, null, false)); }
    void showList(String title, Callable<List<File>> src) { go(new State(LIST, null, title, src, false)); }
    void search(String title, Callable<List<File>> src) { go(new State(LIST, null, title, src, true)); }
    void home() { go(new State(HOME, null, null, null, false)); }

    void up() {
        if (st.mode == DIR && !st.dir.equals(Ops.ROOT)) openDir(st.dir.getParentFile());
        else back();
    }

    boolean back() {
        if (!selected.isEmpty()) { clearSelection(); return true; }
        if (history.isEmpty()) return false;
        st = history.pop();
        load(true);
        return true;
    }

    private void click(Entry e) {
        if (e.action != null) e.action.run();
        else if (!selected.isEmpty()) toggle(e.f);
        else if (e.dir) openDir(e.f);
        else a.openFile(e.f);
    }

    // ---- 選取 ----

    void toggle(File f) {
        if (!selected.remove(f)) selected.add(f);
        adapter.notifyDataSetChanged();
        a.updateBar();
    }

    void selectAll() {
        for (Entry e : entries) if (e.f != null) selected.add(e.f);
        adapter.notifyDataSetChanged();
        a.updateBar();
    }

    void clearSelection() {
        selected.clear();
        adapter.notifyDataSetChanged();
        a.updateBar();
    }

    List<File> selectedInOrder() {
        List<File> out = new ArrayList<>();
        for (Entry e : entries) if (e.f != null && selected.contains(e.f)) out.add(e.f);
        return out;
    }

    // ---- 載入 ----

    void refresh() { load(false); }

    private void load(boolean toTop) {
        int g = ++gen;
        State s = st;
        header.setText(s.mode == DIR && a.sort == MainActivity.SORT_SIZE ? "計算資料夾大小中…" : "載入中…");
        a.bg.execute(() -> {
            List<Entry> out;
            String err = null;
            try {
                out = build(s);
            } catch (Exception ex) {
                out = new ArrayList<>();
                err = ex.getMessage();
            }
            List<Entry> fin = out;
            String fe = err;
            a.runOnUiThread(() -> {
                if (g != gen) return;
                entries.clear();
                entries.addAll(fin);
                selected.retainAll(files(fin));
                adapter.notifyDataSetChanged();
                if (toTop) list.setSelection(0);
                header.setText(headerText(s) + (fe != null ? "（錯誤：" + fe + "）" : ""));
                a.updateBar();
            });
        });
    }

    private static Set<File> files(List<Entry> es) {
        Set<File> out = new LinkedHashSet<>();
        for (Entry e : es) if (e.f != null) out.add(e.f);
        return out;
    }

    private String headerText(State s) {
        switch (s.mode) {
            case DIR: return "📂 " + rel(s.dir) + (s.dir.equals(Ops.ROOT) ? "" : "　⬆ 上一層");
            case LIST: return s.title + "（" + entries.size() + "）　⬅ 返回";
            default: return "🏠 首頁";
        }
    }

    private List<Entry> build(State s) throws Exception {
        List<Entry> out = new ArrayList<>();
        if (s.mode == HOME) return a.homeEntries(this);
        if (s.mode == LIST) {
            for (File f : s.src.call()) out.add(entry(f, true, -1));
            return out;
        }
        File[] kids = s.dir.listFiles();
        if (kids == null) throw new Exception("無法讀取這個資料夾");
        if (a.sort == MainActivity.SORT_SIZE && !Ops.sizes.containsKey(s.dir.getPath()))
            Ops.scan(s.dir, false, m -> {});
        long total = Ops.sizes.getOrDefault(s.dir.getPath(), -1L);
        for (File f : kids) if (a.showHidden || !f.getName().startsWith(".")) out.add(entry(f, false, total));
        Comparator<Entry> c;
        if (a.sort == MainActivity.SORT_SIZE) c = (x, y) -> Long.compare(y.size, x.size);
        else if (a.sort == MainActivity.SORT_DATE) c = (x, y) -> Long.compare(y.time, x.time);
        else c = (x, y) -> x.name.compareToIgnoreCase(y.name);
        Comparator<Entry> dirsFirst = (x, y) -> Boolean.compare(y.dir, x.dir);
        out.sort(a.sort == MainActivity.SORT_SIZE ? c : dirsFirst.thenComparing(c));
        return out;
    }

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm").withZone(ZoneId.systemDefault());

    private Entry entry(File f, boolean showPath, long parentSize) {
        Entry e = new Entry();
        e.f = f;
        e.name = f.getName();
        e.dir = f.isDirectory();
        e.time = f.lastModified();
        e.size = e.dir ? Ops.sizes.getOrDefault(f.getPath(), -1L) : f.length();
        e.icon = icon(f, e.dir);
        StringBuilder sub = new StringBuilder();
        if (showPath) sub.append(rel(f.getParentFile())).append("\n");
        if (e.size >= 0) {
            sub.append(Formatter.formatFileSize(a, e.size));
            if (parentSize > 0) sub.append(String.format(Locale.ROOT, "（%.1f%%）", e.size * 100.0 / parentSize));
        } else if (e.dir) {
            String[] n = f.list();
            sub.append(n == null ? 0 : n.length).append(" 項");
        }
        e.sub = sub.append("　").append(DATE.format(Instant.ofEpochMilli(e.time))).toString();
        return e;
    }

    static String rel(File f) {
        String p = f.getPath(), r = Ops.ROOT.getPath();
        return p.startsWith(r) ? "內部儲存" + p.substring(r.length()) : p;
    }

    static String icon(File f, boolean dir) {
        if (dir) return "📁";
        String n = f.getName().toLowerCase(Locale.ROOT);
        int dot = n.lastIndexOf('.');
        String ext = dot >= 0 ? n.substring(dot + 1) : "";
        String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        if (ext.matches("apks?|xapk")) return "🤖";
        if (ext.matches("zip|rar|7z|tar|gz")) return "🗜️";
        if (mime == null) return "📄";
        if (mime.startsWith("image/")) return "🖼️";
        if (mime.startsWith("video/")) return "🎬";
        if (mime.startsWith("audio/")) return "🎵";
        if (mime.equals("application/pdf")) return "📕";
        return "📄";
    }

    private View row(Entry e, View v) {
        LinearLayout r = (LinearLayout) v;
        if (r == null) {
            r = new LinearLayout(a);
            r.setGravity(Gravity.CENTER_VERTICAL);
            r.setPadding(dp(12), dp(8), dp(12), dp(8));
            TextView ic = new TextView(a);
            ic.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
            ic.setGravity(Gravity.CENTER);
            r.addView(ic, new LinearLayout.LayoutParams(dp(44), -2));
            TextView t = new TextView(a);
            t.setTextSize(16);
            t.setPadding(dp(10), 0, 0, 0);
            r.addView(t, new LinearLayout.LayoutParams(0, -2, 1));
        }
        ((TextView) r.getChildAt(0)).setText(e.icon);
        SpannableString s = new SpannableString(e.name + (e.sub.isEmpty() ? "" : "\n" + e.sub));
        if (!e.sub.isEmpty()) {
            int st = e.name.length() + 1;
            s.setSpan(new RelativeSizeSpan(0.8f), st, s.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            s.setSpan(new ForegroundColorSpan(Color.GRAY), st, s.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        ((TextView) r.getChildAt(1)).setText(s);
        r.setBackgroundColor(e.f != null && selected.contains(e.f) ? 0x553F8EFC : Color.TRANSPARENT);
        return r;
    }

    int dp(int x) { return (int) (x * a.getResources().getDisplayMetrics().density); }
}
