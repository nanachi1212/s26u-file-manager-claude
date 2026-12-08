package app.filemanager;

import android.content.ContentResolver;
import android.database.Cursor;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/** 檔案操作；全部在背景執行緒呼叫。changed 收集異動路徑，事後交給 MediaStore 重新索引。 */
final class Ops {
    static final File ROOT = Environment.getExternalStorageDirectory();
    /** 資料夾路徑 → 總大小（掃描過才有）。 */
    static final Map<String, Long> sizes = new ConcurrentHashMap<>();
    /** 最近一次全機掃描找到的最大檔案，由大到小。 */
    static volatile List<File> biggest = Collections.emptyList();

    interface Progress { void on(String msg); }

    static File unique(File dir, String name, boolean keepExt) {
        File f = new File(dir, name);
        if (!f.exists()) return f;
        int dot = keepExt ? name.lastIndexOf('.') : -1;
        String base = dot > 0 ? name.substring(0, dot) : name, ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; ; i++) {
            f = new File(dir, base + " (" + i + ")" + ext);
            if (!f.exists()) return f;
        }
    }

    private static boolean isInside(File child, File parent) throws IOException {
        String c = child.getCanonicalPath() + "/", p = parent.getCanonicalPath() + "/";
        return c.startsWith(p);
    }

    /** 複製或移動到 dstDir；同名自動改成「名稱 (1)」，不覆蓋。 */
    static void copyInto(File src, File dstDir, boolean move, List<String> changed, Progress p) throws IOException {
        if (move && dstDir.equals(src.getParentFile())) return;
        if (src.isDirectory() && isInside(dstDir, src))
            throw new IOException("不能把資料夾放進它自己裡面：" + src.getName());
        File dst = unique(dstDir, src.getName(), !src.isDirectory());
        if (move && src.renameTo(dst)) {
            changed.add(src.getPath());
            changed.add(dst.getPath());
            return;
        }
        copyTree(src, dst, changed, p);
        if (move) delete(src, changed); // 全部複製成功才刪來源
    }

    private static void copyTree(File src, File dst, List<String> changed, Progress p) throws IOException {
        if (src.isDirectory()) {
            if (!dst.mkdirs() && !dst.isDirectory()) throw new IOException("無法建立資料夾：" + dst);
            File[] kids = src.listFiles();
            if (kids != null) for (File k : kids) copyTree(k, new File(dst, k.getName()), changed, p);
        } else {
            p.on(src.getName());
            Files.copy(src.toPath(), dst.toPath());
            dst.setLastModified(src.lastModified());
            changed.add(dst.getPath());
        }
    }

    static void delete(File f, List<String> changed) throws IOException {
        if (!Files.isSymbolicLink(f.toPath()) && f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) delete(k, changed);
        }
        if (!f.delete() && f.exists()) throw new IOException("無法刪除：" + f.getPath());
        changed.add(f.getPath());
    }

    static void rename(File f, String name, List<String> changed) throws IOException {
        if (name.isEmpty() || name.contains("/")) throw new IOException("名稱不能是空的或含有 /");
        File dst = new File(f.getParentFile(), name);
        if (dst.equals(f)) return;
        if (dst.exists()) throw new IOException("已經有同名的檔案：" + name);
        if (!f.renameTo(dst)) throw new IOException("無法重新命名：" + f.getName());
        changed.add(f.getPath());
        changed.add(dst.getPath());
    }

    static File zip(List<File> items, File dstDir, List<String> changed, Progress p) throws IOException {
        String base = items.size() == 1 ? items.get(0).getName() : dstDir.getName();
        File out = unique(dstDir, base + ".zip", true);
        try (ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(out)))) {
            for (File f : items) addZip(zos, f, f.getName(), p);
        } catch (IOException e) {
            out.delete();
            throw e;
        }
        changed.add(out.getPath());
        return out;
    }

    private static void addZip(ZipOutputStream zos, File f, String entry, Progress p) throws IOException {
        if (f.isDirectory()) {
            zos.putNextEntry(new ZipEntry(entry + "/"));
            zos.closeEntry();
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) addZip(zos, k, entry + "/" + k.getName(), p);
        } else {
            p.on(f.getName());
            ZipEntry e = new ZipEntry(entry);
            e.setTime(f.lastModified());
            zos.putNextEntry(e);
            Files.copy(f.toPath(), zos);
            zos.closeEntry();
        }
    }

    /** 解壓到 zip 旁邊的同名資料夾。檔名編碼依序試 UTF-8、Big5、GBK。 */
    // ponytail: 編碼用「解得開就算對」判斷，GBK 壓的檔偶爾會被 Big5 解成亂碼；真的遇到再加手動選編碼
    static File unzip(File zip, List<String> changed, Progress p) throws IOException {
        File dst = unique(zip.getParentFile(), zip.getName().replaceFirst("(?i)\\.zip$", ""), false);
        String root = dst.getCanonicalPath() + "/";
        for (String cs : new String[]{"UTF-8", "Big5", "GBK"}) {
            List<? extends ZipEntry> entries;
            try (ZipFile zf = new ZipFile(zip, Charset.forName(cs))) {
                try {
                    entries = Collections.list(zf.entries()); // 先解碼全部檔名，編碼不對就在寫檔前失敗
                } catch (IllegalArgumentException wrongCharset) {
                    continue;
                }
                for (ZipEntry e : entries) {
                    File out = new File(dst, e.getName());
                    if (!(out.getCanonicalPath() + "/").startsWith(root))
                        throw new IOException("壓縮檔內有不安全的路徑：" + e.getName());
                    if (e.isDirectory()) {
                        out.mkdirs();
                        continue;
                    }
                    out.getParentFile().mkdirs();
                    p.on(e.getName());
                    try (InputStream in = zf.getInputStream(e)) {
                        Files.copy(in, out.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    }
                    if (e.getTime() > 0) out.setLastModified(e.getTime());
                    changed.add(out.getPath());
                }
                return dst;
            } catch (ZipException e) {
                throw new IOException("不是有效的 zip 檔或已損毀：" + e.getMessage());
            }
        }
        throw new IOException("看不懂壓縮檔裡的檔名編碼");
    }

    /** 計算 dir 底下每個資料夾的大小存進 sizes；top 不為 null 時順便收集最大的 100 個檔案。 */
    static void scan(File dir, boolean top, Progress p) throws IOException {
        Deque<long[]> stack = new ArrayDeque<>();
        PriorityQueue<Object[]> big = new PriorityQueue<>((a, b) -> Long.compare((long) a[1], (long) b[1]));
        int[] n = {0};
        Files.walkFileTree(dir.toPath(), new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes a) {
                stack.push(new long[1]);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
                if (!stack.isEmpty()) stack.peek()[0] += a.size();
                if (top) {
                    big.add(new Object[]{f, a.size()});
                    if (big.size() > 100) big.poll();
                }
                if (++n[0] % 500 == 0) p.on("已掃描 " + n[0] + " 個檔案…");
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFileFailed(Path f, IOException e) {
                return FileVisitResult.CONTINUE; // 例如 Android/data 讀不到，略過
            }
            @Override public FileVisitResult postVisitDirectory(Path d, IOException e) {
                long s = stack.pop()[0];
                sizes.put(d.toString(), s);
                if (!stack.isEmpty()) stack.peek()[0] += s;
                return FileVisitResult.CONTINUE;
            }
        });
        if (top) {
            List<File> out = new ArrayList<>();
            while (!big.isEmpty()) out.add(0, ((Path) big.poll()[0]).toFile());
            biggest = out;
        }
    }

    // ---- MediaStore 查詢（系統已建好索引，整支手機搜尋不用自己掃） ----

    static List<File> query(ContentResolver cr, String sel, String[] args, int limit) {
        Bundle q = new Bundle();
        q.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, sel);
        q.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args);
        q.putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, MediaStore.MediaColumns.DATE_MODIFIED + " DESC");
        q.putInt(ContentResolver.QUERY_ARG_LIMIT, limit);
        List<File> out = new ArrayList<>();
        try (Cursor c = cr.query(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL),
                new String[]{MediaStore.MediaColumns.DATA}, q, null)) {
            while (c != null && c.moveToNext()) {
                String path = c.getString(0);
                if (path == null) continue;
                File f = new File(path);
                if (f.exists()) out.add(f);
            }
        }
        return out;
    }

    /** 副檔名條件，例如 ext("pdf","doc") → 路徑結尾是 .pdf 或 .doc。 */
    static List<File> byExt(ContentResolver cr, String... exts) {
        StringBuilder sel = new StringBuilder();
        String[] args = new String[exts.length];
        for (int i = 0; i < exts.length; i++) {
            sel.append(i == 0 ? "(" : " OR ").append("_data LIKE ?");
            args[i] = "%." + exts[i];
        }
        return query(cr, sel.append(")").toString(), args, 1000);
    }

    static List<File> byMediaType(ContentResolver cr, int type) {
        return query(cr, MediaStore.Files.FileColumns.MEDIA_TYPE + "=?", new String[]{String.valueOf(type)}, 1000);
    }

    static List<File> recent(ContentResolver cr) {
        return query(cr, "_size > 0 AND _data NOT LIKE '%/Android/%' AND _data NOT LIKE '%/.%'", null, 300);
    }

    /** 名稱含 q 的資料夾在前、檔案在後；資料夾從檔案路徑推出來，所以空資料夾找不到。 */
    static List<File> search(ContentResolver cr, String q) {
        String like = "%" + q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        List<File> hits = query(cr, "_data LIKE ? ESCAPE '\\'", new String[]{like}, 3000);
        String ql = q.toLowerCase(Locale.ROOT);
        LinkedHashSet<File> dirs = new LinkedHashSet<>();
        List<File> files = new ArrayList<>();
        for (File f : hits) {
            if (f.getName().toLowerCase(Locale.ROOT).contains(ql) && files.size() < 500) files.add(f);
            for (File d = f.getParentFile(); d != null && d.getPath().startsWith(ROOT.getPath() + "/"); d = d.getParentFile())
                if (d.getName().toLowerCase(Locale.ROOT).contains(ql)) dirs.add(d);
        }
        List<File> out = new ArrayList<>(dirs);
        out.removeAll(files); // 資料夾本身也在索引裡時避免重複
        out.addAll(files);
        return out;
    }
}
