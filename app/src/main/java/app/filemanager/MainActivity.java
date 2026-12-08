package app.filemanager;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.provider.MediaStore;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.text.format.Formatter;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.MimeTypeMap;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import androidx.core.content.FileProvider;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    static final int SORT_NAME = 0, SORT_SIZE = 1, SORT_DATE = 2;
    private static final int M_NEW = 1, M_HIDDEN = 2, M_DUAL = 3, M_NAME = 4, M_SIZE = 5, M_DATE = 6, M_REFRESH = 7;

    final ExecutorService bg = Executors.newCachedThreadPool();
    volatile int sort;
    volatile boolean showHidden;
    private boolean dual;
    private SharedPreferences prefs;
    private final Pane[] panes = new Pane[2];
    private Pane active;
    private LinearLayout panesBox;
    private EditText search;
    private boolean quietSearch;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final List<File> clip = new ArrayList<>();
    private boolean clipCut;
    private HorizontalScrollView barScroll;
    private TextView barInfo;
    private Button bAll, bCopy, bCut, bDel, bRen, bZip, bShare, bLoc, bToOther, bMvOther, bCancel, bPaste, bClearClip;
    private AlertDialog permDialog;

    interface Job { void run(List<String> changed, Ops.Progress p) throws Exception; }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("prefs", MODE_PRIVATE);
        sort = prefs.getInt("sort", SORT_NAME);
        showHidden = prefs.getBoolean("hidden", false);
        dual = prefs.getBoolean("dual", false);

        Button home = new Button(this);
        home.setText("🏠");
        home.setOnClickListener(v -> active.home());
        search = new EditText(this);
        search.setHint("搜尋整支手機的檔案或資料夾");
        search.setSingleLine(true);
        search.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        search.setOnEditorActionListener((v, id, e) -> { hideKeyboard(); return true; });
        Runnable doSearch = this::doSearch;
        search.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence c, int a, int x, int d) {}
            public void onTextChanged(CharSequence c, int a, int x, int d) {}
            public void afterTextChanged(Editable e) {
                h.removeCallbacks(doSearch);
                if (!quietSearch) h.postDelayed(doSearch, 350);
            }
        });
        LinearLayout top = new LinearLayout(this);
        top.addView(home, new LinearLayout.LayoutParams(-2, -2));
        top.addView(search, new LinearLayout.LayoutParams(0, -2, 1));

        panes[0] = new Pane(this);
        panes[1] = new Pane(this);
        active = panes[0];
        panesBox = new LinearLayout(this);
        panesBox.addView(panes[0].view);
        panesBox.addView(panes[1].view);
        layoutPanes();

        LinearLayout bar = new LinearLayout(this);
        barInfo = new TextView(this);
        barInfo.setPadding(panes[0].dp(8), 0, panes[0].dp(8), 0);
        bar.addView(barInfo);
        bar.setGravity(android.view.Gravity.CENTER_VERTICAL);
        bAll = btn(bar, "全選", v -> active.selectAll());
        bCopy = btn(bar, "複製", v -> toClip(false));
        bCut = btn(bar, "剪下", v -> toClip(true));
        bPaste = btn(bar, "貼上到這裡", v -> paste());
        bClearClip = btn(bar, "清空剪貼簿", v -> { clip.clear(); updateBar(); });
        bToOther = btn(bar, "複製到另一欄", v -> toOther(false));
        bMvOther = btn(bar, "移到另一欄", v -> toOther(true));
        bDel = btn(bar, "刪除", v -> confirmDelete());
        bRen = btn(bar, "重新命名", v -> rename());
        bZip = btn(bar, "壓縮成 zip", v -> zip());
        bShare = btn(bar, "分享", v -> share());
        bLoc = btn(bar, "所在位置", v -> active.openDir(active.selectedInOrder().get(0).getParentFile()));
        bCancel = btn(bar, "取消選取", v -> active.clearSelection());
        barScroll = new HorizontalScrollView(this);
        barScroll.addView(bar);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setFitsSystemWindows(true);
        root.addView(top, new LinearLayout.LayoutParams(-1, -2));
        root.addView(panesBox, new LinearLayout.LayoutParams(-1, 0, 1));
        root.addView(barScroll, new LinearLayout.LayoutParams(-1, -2));
        setContentView(root);
        setActive(active);
    }

    private Button btn(LinearLayout bar, String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        bar.addView(b);
        return b;
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!Environment.isExternalStorageManager()) {
            if (permDialog == null || !permDialog.isShowing())
                permDialog = new AlertDialog.Builder(this)
                        .setTitle("需要「所有檔案存取權」")
                        .setMessage("檔案管理要能讀寫整支手機的檔案。\n按「去開啟」，把「檔案管理」的開關打開，再按返回鍵回來。")
                        .setCancelable(false)
                        .setPositiveButton("去開啟", (d, w) -> startActivity(new Intent(
                                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                Uri.parse("package:" + getPackageName()))))
                        .show();
            return;
        }
        for (Pane p : panes) p.refresh(); // 離開期間檔案可能變了
    }

    @Override
    protected void onDestroy() {
        bg.shutdownNow();
        super.onDestroy();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (active.back()) {
            if (!active.isSearch() && search.length() > 0) {
                quietSearch = true;
                search.setText("");
                quietSearch = false;
            }
        } else {
            super.onBackPressed();
        }
    }

    @Override
    public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        layoutPanes();
    }

    // ---- 雙欄 ----

    private void layoutPanes() {
        boolean wide = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        panesBox.setOrientation(wide ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        for (Pane p : panes)
            p.view.setLayoutParams(wide ? new LinearLayout.LayoutParams(0, -1, 1) : new LinearLayout.LayoutParams(-1, 0, 1));
        panes[1].view.setVisibility(dual ? View.VISIBLE : View.GONE);
    }

    void setActive(Pane p) {
        active = p;
        for (Pane x : panes) x.header.setBackgroundColor(dual && x == p ? 0x663F8EFC : 0x223F8EFC);
        updateBar();
    }

    private Pane other() { return active == panes[0] ? panes[1] : panes[0]; }

    // ---- 首頁 ----

    List<Pane.Entry> homeEntries(Pane p) {
        ContentResolver cr = getContentResolver();
        StatFs fs = new StatFs(Ops.ROOT.getPath());
        long total = fs.getTotalBytes(), free = fs.getAvailableBytes();
        File dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        File cam = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "Camera");
        List<Pane.Entry> out = new ArrayList<>();
        out.add(link("📱", "內部儲存", "已用 " + fmt(total - free) + "／共 " + fmt(total) + "，剩 " + fmt(free), () -> p.openDir(Ops.ROOT)));
        out.add(link("⬇️", "下載", "Download 資料夾", () -> p.openDir(dl)));
        out.add(link("📷", "相機照片", "DCIM/Camera", () -> p.openDir(cam.isDirectory() ? cam : cam.getParentFile())));
        out.add(link("🕘", "最近檔案", "最近修改的 300 個檔案，看得到放在哪個資料夾",
                () -> p.showList("🕘 最近檔案", () -> Ops.recent(cr))));
        out.add(link("🖼️", "圖片", "整支手機的圖片", () -> p.showList("🖼️ 圖片",
                () -> Ops.byMediaType(cr, MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE))));
        out.add(link("🎬", "影片", "整支手機的影片", () -> p.showList("🎬 影片",
                () -> Ops.byMediaType(cr, MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO))));
        out.add(link("🎵", "音樂與錄音", "整支手機的音訊檔", () -> p.showList("🎵 音樂與錄音",
                () -> Ops.byMediaType(cr, MediaStore.Files.FileColumns.MEDIA_TYPE_AUDIO))));
        out.add(link("📄", "文件", "PDF、Word、Excel、PPT、TXT、EPUB", () -> p.showList("📄 文件",
                () -> Ops.byExt(cr, "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "epub", "md", "csv"))));
        out.add(link("🤖", "安裝檔 APK", "可順手清掉裝過的安裝檔", () -> p.showList("🤖 安裝檔 APK",
                () -> Ops.byExt(cr, "apk", "apks", "xapk"))));
        out.add(link("🗜️", "壓縮檔", "zip、rar、7z", () -> p.showList("🗜️ 壓縮檔",
                () -> Ops.byExt(cr, "zip", "rar", "7z", "tar", "gz"))));
        out.add(link("📊", "儲存空間分析", "資料夾依大小排序，找出誰在吃空間", () -> analyze(p, false)));
        out.add(link("🏆", "最大的 100 個檔案", "一眼看到最佔空間的檔案", () -> analyze(p, true)));
        return out;
    }

    private static Pane.Entry link(String icon, String name, String sub, Runnable action) {
        Pane.Entry e = new Pane.Entry();
        e.icon = icon;
        e.name = name;
        e.sub = sub;
        e.action = action;
        return e;
    }

    private String fmt(long bytes) { return Formatter.formatFileSize(this, bytes); }

    private void analyze(Pane p, boolean biggest) {
        Runnable show = () -> {
            if (biggest) {
                p.showList("🏆 最大的檔案", () -> {
                    List<File> l = new ArrayList<>();
                    for (File f : Ops.biggest) if (f.exists()) l.add(f);
                    return l;
                });
            } else {
                setSort(SORT_SIZE);
                p.openDir(Ops.ROOT);
            }
        };
        if (Ops.sizes.containsKey(Ops.ROOT.getPath()) && !Ops.biggest.isEmpty()) show.run();
        else run("掃描整支手機", (ch, pr) -> Ops.scan(Ops.ROOT, true, pr), show);
    }

    // ---- 搜尋 ----

    private void doSearch() {
        String q = search.getText().toString().trim();
        if (q.isEmpty()) {
            if (active.isSearch()) active.back();
            return;
        }
        ContentResolver cr = getContentResolver();
        active.search("🔍「" + q + "」", () -> Ops.search(cr, q));
    }

    private void hideKeyboard() {
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(search.getWindowToken(), 0);
    }

    // ---- 開檔 ----

    void openFile(File f) {
        if (f.getName().toLowerCase(Locale.ROOT).endsWith(".zip")) {
            new AlertDialog.Builder(this)
                    .setTitle(f.getName())
                    .setItems(new String[]{"解壓縮到這裡", "用其他 App 開啟"}, (d, w) -> {
                        if (w == 0) run("解壓縮", (ch, pr) -> Ops.unzip(f, ch, pr), null);
                        else view(f);
                    })
                    .show();
        } else {
            view(f);
        }
    }

    private void view(File f) {
        Intent i = new Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri(f), mime(f))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(i);
        } catch (ActivityNotFoundException e) {
            toast("手機上沒有能開這種檔案的 App");
        }
    }

    private Uri uri(File f) { return FileProvider.getUriForFile(this, getPackageName() + ".files", f); }

    private static String mime(File f) {
        String n = f.getName().toLowerCase(Locale.ROOT);
        String m = MimeTypeMap.getSingleton().getMimeTypeFromExtension(n.substring(n.lastIndexOf('.') + 1));
        return m != null ? m : "*/*";
    }

    // ---- 批次操作 ----

    void updateBar() {
        if (barScroll == null) return;
        Pane p = active;
        int n = p.selected.size();
        boolean sel = n > 0;
        boolean otherDir = dual && other().dir() != null;
        boolean canPaste = !sel && !clip.isEmpty() && p.dir() != null;
        barInfo.setText(sel ? "已選 " + n + " 個"
                : canPaste ? "剪貼簿 " + clip.size() + " 個（" + (clipCut ? "剪下" : "複製") + "）" : "");
        for (View v : new View[]{bAll, bCopy, bCut, bDel, bRen, bZip, bShare, bCancel}) vis(v, sel);
        vis(bLoc, n == 1 && p.mode() == Pane.LIST);
        vis(bToOther, sel && otherDir);
        vis(bMvOther, sel && otherDir);
        vis(bPaste, canPaste);
        vis(bClearClip, canPaste);
        vis(barScroll, sel || canPaste);
    }

    private static void vis(View v, boolean show) { v.setVisibility(show ? View.VISIBLE : View.GONE); }

    private void toClip(boolean cut) {
        clip.clear();
        clip.addAll(active.selectedInOrder());
        clipCut = cut;
        active.clearSelection();
        toast((cut ? "已剪下 " : "已複製 ") + clip.size() + " 個，進到目標資料夾按「貼上到這裡」");
    }

    private void paste() {
        File dst = active.dir();
        List<File> items = new ArrayList<>(clip);
        boolean cut = clipCut;
        run(cut ? "移動中" : "複製中", (ch, pr) -> { for (File f : items) Ops.copyInto(f, dst, cut, ch, pr); },
                () -> { if (cut) clip.clear(); });
    }

    private void toOther(boolean move) {
        File dst = other().dir();
        List<File> items = active.selectedInOrder();
        run(move ? "移動中" : "複製中", (ch, pr) -> { for (File f : items) Ops.copyInto(f, dst, move, ch, pr); }, null);
    }

    private void confirmDelete() {
        List<File> items = active.selectedInOrder();
        new AlertDialog.Builder(this)
                .setTitle("刪除 " + items.size() + " 個項目？")
                .setMessage("資料夾會連同裡面的東西一起刪掉，刪了無法復原。\n\n" + names(items))
                .setPositiveButton("刪除", (d, w) -> run("刪除中", (ch, pr) -> {
                    for (File f : items) Ops.delete(f, ch);
                }, null))
                .setNegativeButton("取消", null)
                .show();
    }

    private static String names(List<File> items) {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < items.size() && i < 8; i++) s.append("・").append(items.get(i).getName()).append("\n");
        if (items.size() > 8) s.append("…等 ").append(items.size()).append(" 個");
        return s.toString();
    }

    private void rename() {
        List<File> items = active.selectedInOrder();
        EditText in = new EditText(this);
        in.setSingleLine(true);
        AlertDialog.Builder d = new AlertDialog.Builder(this).setView(in).setNegativeButton("取消", null);
        if (items.size() == 1) {
            File f = items.get(0);
            String n = f.getName();
            in.setText(n);
            int dot = f.isDirectory() ? -1 : n.lastIndexOf('.');
            in.setSelection(0, dot > 0 ? dot : n.length());
            d.setTitle("重新命名").setPositiveButton("確定", (x, w) -> {
                String nn = in.getText().toString().trim();
                run("重新命名", (ch, pr) -> Ops.rename(f, nn, ch), null);
            });
        } else {
            d.setTitle("批次重新命名 " + items.size() + " 個")
                    .setMessage("輸入新名稱，會依目前順序變成「名稱 (1).jpg」「名稱 (2).jpg」…，副檔名不變。")
                    .setPositiveButton("確定", (x, w) -> {
                        String base = in.getText().toString().trim();
                        run("批次重新命名", (ch, pr) -> {
                            for (int i = 0; i < items.size(); i++) {
                                File f = items.get(i);
                                String n = f.getName();
                                int dot = f.isDirectory() ? -1 : n.lastIndexOf('.');
                                String nn = base + " (" + (i + 1) + ")" + (dot > 0 ? n.substring(dot) : "");
                                File t = new File(f.getParentFile(), nn);
                                if (t.exists() && !t.equals(f)) nn = Ops.unique(f.getParentFile(), nn, !f.isDirectory()).getName();
                                Ops.rename(f, nn, ch);
                            }
                        }, null);
                    });
        }
        d.show();
        in.requestFocus();
    }

    private void zip() {
        List<File> items = active.selectedInOrder();
        File dst = active.dir() != null ? active.dir() : items.get(0).getParentFile();
        run("壓縮中", (ch, pr) -> Ops.zip(items, dst, ch, pr), null);
    }

    private void share() {
        ArrayList<Uri> uris = new ArrayList<>();
        for (File f : active.selectedInOrder()) if (f.isFile()) uris.add(uri(f));
        if (uris.isEmpty()) { toast("資料夾不能直接分享，可以先壓縮成 zip"); return; }
        Intent i = new Intent(Intent.ACTION_SEND_MULTIPLE)
                .setType("*/*")
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(i, "分享 " + uris.size() + " 個檔案"));
    }

    private void newFolder() {
        File dir = active.dir();
        if (dir == null) { toast("先進到要新增的資料夾裡"); return; }
        EditText in = new EditText(this);
        in.setSingleLine(true);
        in.setText("新資料夾");
        in.selectAll();
        new AlertDialog.Builder(this).setTitle("新增資料夾").setView(in)
                .setPositiveButton("建立", (d, w) -> {
                    File f = new File(dir, in.getText().toString().trim());
                    if (f.getName().isEmpty() || f.exists() || !f.mkdir()) toast("無法建立（名稱空白或已存在）");
                    else active.refresh();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 背景執行檔案操作，顯示進度，結束後重新整理兩欄並更新 MediaStore 索引。 */
    // ponytail: 進行中不能取消；大量搬檔真的需要再加取消鈕
    private void run(String title, Job job, Runnable done) {
        AlertDialog d = new AlertDialog.Builder(this).setTitle(title).setMessage("準備中…").setCancelable(false).show();
        long[] last = {0};
        Ops.Progress prog = msg -> {
            long now = System.currentTimeMillis();
            if (now - last[0] < 150) return;
            last[0] = now;
            runOnUiThread(() -> d.setMessage(msg));
        };
        bg.execute(() -> {
            List<String> changed = new ArrayList<>();
            String err = null;
            try {
                job.run(changed, prog);
            } catch (Exception e) {
                err = e.getMessage() != null ? e.getMessage() : e.toString();
            }
            if (!changed.isEmpty()) {
                Ops.sizes.clear();
                MediaScannerConnection.scanFile(this, changed.toArray(new String[0]), null, null);
            }
            String fe = err;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                d.dismiss();
                for (Pane p : panes) p.clearSelection();
                if (fe != null) new AlertDialog.Builder(this).setTitle("沒有全部完成").setMessage(fe).setPositiveButton("好", null).show();
                else if (done != null) done.run();
                for (Pane p : panes) p.refresh();
            });
        });
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }

    // ---- 選單 ----

    private void setSort(int s) {
        sort = s;
        prefs.edit().putInt("sort", s).apply();
        invalidateOptionsMenu();
        for (Pane p : panes) p.refresh();
    }

    @Override
    public boolean onCreateOptionsMenu(Menu m) {
        m.add(0, M_NEW, 0, "新增資料夾");
        m.add(0, M_HIDDEN, 0, "顯示隱藏檔").setCheckable(true).setChecked(showHidden);
        m.add(0, M_DUAL, 0, "雙欄").setCheckable(true).setChecked(dual);
        m.add(1, M_NAME, 0, "依名稱排序").setChecked(sort == SORT_NAME);
        m.add(1, M_SIZE, 0, "依大小排序（含資料夾大小）").setChecked(sort == SORT_SIZE);
        m.add(1, M_DATE, 0, "依日期排序（新的在前）").setChecked(sort == SORT_DATE);
        m.setGroupCheckable(1, true, true);
        m.add(2, M_REFRESH, 0, "重新整理");
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem it) {
        switch (it.getItemId()) {
            case M_NEW: newFolder(); return true;
            case M_HIDDEN:
                showHidden = !showHidden;
                prefs.edit().putBoolean("hidden", showHidden).apply();
                invalidateOptionsMenu();
                for (Pane p : panes) p.refresh();
                return true;
            case M_DUAL:
                dual = !dual;
                prefs.edit().putBoolean("dual", dual).apply();
                invalidateOptionsMenu();
                layoutPanes();
                setActive(dual ? active : panes[0]);
                return true;
            case M_NAME: setSort(SORT_NAME); return true;
            case M_SIZE: setSort(SORT_SIZE); return true;
            case M_DATE: setSort(SORT_DATE); return true;
            case M_REFRESH:
                Ops.sizes.clear();
                Ops.biggest = new ArrayList<>();
                for (Pane p : panes) p.refresh();
                return true;
        }
        return super.onOptionsItemSelected(it);
    }
}
