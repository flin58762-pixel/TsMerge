package com.tsmerge;

import android.Manifest;
import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class MainActivity extends Activity {

    private static final int REQ_TREE = 1001;
    private static final int REQ_PERM = 1002;

    private TextView tvLog, tvDir;
    private EditText etName;
    private Button btnPick, btnRun, btnCheck;
    private ProgressBar progress;

    private Uri treeUri;
    private String dirName = "output";
    private volatile boolean running = false;

    /** 按文件名里的数字做自然排序，保证 0000、0001、... 0099、0100 的顺序 */
    private static final Comparator<String> NATURAL = new Comparator<String>() {
        @Override
        public int compare(String a, String b) {
            int i = 0, j = 0;
            while (i < a.length() && j < b.length()) {
                char ca = a.charAt(i), cb = b.charAt(j);
                if (Character.isDigit(ca) && Character.isDigit(cb)) {
                    int si = i, sj = j;
                    while (i < a.length() && Character.isDigit(a.charAt(i))) i++;
                    while (j < b.length() && Character.isDigit(b.charAt(j))) j++;
                    String na = a.substring(si, i).replaceFirst("^0+(?!$)", "");
                    String nb = b.substring(sj, j).replaceFirst("^0+(?!$)", "");
                    if (na.length() != nb.length()) return na.length() - nb.length();
                    int c = na.compareTo(nb);
                    if (c != 0) return c;
                } else {
                    if (ca != cb) return ca - cb;
                    i++;
                    j++;
                }
            }
            return (a.length() - i) - (b.length() - j);
        }
    };

    private interface Progress {
        void on(String msg, int percent);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        tvLog = findViewById(R.id.tvLog);
        tvDir = findViewById(R.id.tvDir);
        etName = findViewById(R.id.etName);
        btnPick = findViewById(R.id.btnPick);
        btnRun = findViewById(R.id.btnRun);
        btnCheck = findViewById(R.id.btnCheck);
        progress = findViewById(R.id.progress);

        btnPick.setOnClickListener(v -> pickTree());
        btnRun.setOnClickListener(v -> startMerge());
        btnCheck.setOnClickListener(v -> selfCheck());

        if (Build.VERSION.SDK_INT < 29
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_PERM);
        }
    }

    // ------------------------------------------------------------------ UI

    private void log(String s) {
        runOnUiThread(() -> {
            tvLog.append(s + "\n");
        });
    }

    private void toast(String s) {
        runOnUiThread(() -> Toast.makeText(this, s, Toast.LENGTH_SHORT).show());
    }

    private void setPct(int p) {
        runOnUiThread(() -> progress.setProgress(p));
    }

    private void busy(boolean b) {
        runOnUiThread(() -> {
            btnPick.setEnabled(!b);
            btnRun.setEnabled(!b && treeUri != null);
            btnCheck.setEnabled(!b);
        });
    }

    // -------------------------------------------------------------- 选择目录

    private static final String MT_PKG = "bin.mt.plus";

    private void pickTree() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);

        // 1. 先尝试让 MT 管理器接管（MT 是否声明了 SAF 目录选择器由它自己决定）
        if (isInstalled(MT_PKG)) {
            try {
                Intent mt = new Intent(i);
                mt.setPackage(MT_PKG);
                startActivityForResult(mt, REQ_TREE);
                log("已尝试用 MT 管理器打开目录选择器");
                return;
            } catch (Exception e) {
                log("MT 管理器不支持直接选目录（" + e.getClass().getSimpleName()
                        + "），回落到系统选择器");
            }
        } else {
            log("未检测到 MT 管理器，使用系统选择器");
        }

        // 2. 回落：系统 / 任意已注册的文件管理器
        try {
            startActivityForResult(i, REQ_TREE);
        } catch (Exception e2) {
            try {
                startActivityForResult(Intent.createChooser(i, "选择文件管理器"), REQ_TREE);
            } catch (Exception e3) {
                toast("本机没有可用的「文件选择器」，无法选目录");
            }
        }
    }

    private boolean isInstalled(String pkg) {
        try {
            return getPackageManager().getPackageInfo(pkg, 0) != null;
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_TREE || resultCode != RESULT_OK || data == null) return;
        Uri uri = data.getData();
        if (uri == null) return;
        treeUri = uri;
        try {
            getContentResolver().takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception ignored) {
        }
        dirName = safeName(getTreeName(uri));
        tvDir.setText("已选：" + uri + "\n文件夹名：" + dirName);
        log("已选择文件夹 Uri=" + uri);

        busy(false);
        new Thread(() -> {
            try {
                Map<String, Uri> files = listChildren(treeUri);
                int ts = 0;
                String m3u8 = null;
                for (String n : files.keySet()) {
                    String l = n.toLowerCase();
                    if (l.endsWith(".ts")) ts++;
                    if (l.endsWith(".m3u8")) {
                        if (m3u8 == null || l.equals("index.m3u8")) m3u8 = n;
                    }
                }
                log("扫描结果：" + ts + " 个 .ts 切片，索引文件：" + (m3u8 == null ? "无" : m3u8));
                if (ts == 0 && m3u8 == null) {
                    log("× 这个文件夹里没有可用的 .ts / .m3u8，请重新选择");
                } else {
                    runOnUiThread(() -> btnRun.setEnabled(true));
                }
            } catch (Exception e) {
                log("× 读取文件夹失败：" + e);
            }
        }).start();
    }

    /** 列出 SAF 目录下的所有普通文件：文件名 -> Document Uri */
    private Map<String, Uri> listChildren(Uri tree) throws Exception {
        Map<String, Uri> map = new LinkedHashMap<>();
        String docId = DocumentsContract.getTreeDocumentId(tree);
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
        try (Cursor c = getContentResolver().query(children, new String[]{
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
        }, null, null, null)) {
            if (c == null) throw new IOException("无法枚举目录内容");
            while (c.moveToNext()) {
                String mime = c.getString(2);
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) continue;
                String childId = c.getString(0);
                map.put(c.getString(1),
                        DocumentsContract.buildDocumentUriUsingTree(tree, childId));
            }
        }
        return map;
    }

    private String getTreeName(Uri tree) {
        try {
            String docId = DocumentsContract.getTreeDocumentId(tree);
            Uri doc = DocumentsContract.buildDocumentUriUsingTree(tree, docId);
            try (Cursor c = getContentResolver().query(doc, new String[]{
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    String n = c.getString(0);
                    if (n != null && !n.isEmpty()) return n;
                }
            }
            String tail = docId;
            int k = tail.lastIndexOf(':');
            if (k >= 0) tail = tail.substring(k + 1);
            int s = tail.lastIndexOf('/');
            if (s >= 0) tail = tail.substring(s + 1);
            if (!tail.isEmpty()) return tail;
        } catch (Exception ignored) {
        }
        return "output";
    }

    // -------------------------------------------------------------- 自检

    private void selfCheck() {
        busy(true);
        new Thread(() -> {
            try {
                String bin = resolveFfmpeg();
                log("ffmpeg 可执行文件：" + bin);
                List<String> cmd = new ArrayList<>();
                cmd.add(bin);
                cmd.add("-version");
                String out = execCapture(cmd);
                log(out.trim());
            } catch (Exception e) {
                log("× 自检失败：" + e);
            } finally {
                busy(false);
            }
        }).start();
    }

    // -------------------------------------------------------------- 合成主流程

    private void startMerge() {
        if (running || treeUri == null) return;
        running = true;
        busy(true);
        tvLog.setText("");
        setPct(0);

        final String userOut = etName.getText().toString().trim();

        new Thread(() -> {
            File work = new File(getExternalFilesDir(null), "work");
            try {
                deleteRecursive(work);
                if (!work.mkdirs() && !work.exists()) throw new IOException("无法创建临时目录");

                // 1. 清单
                log("【1/5】读取文件夹清单…");
                Map<String, Uri> files = listChildren(treeUri);
                String m3u8Name = null;
                List<String> tsNames = new ArrayList<>();
                for (String n : files.keySet()) {
                    String l = n.toLowerCase();
                    if (l.endsWith(".ts")) tsNames.add(n);
                    if (l.endsWith(".m3u8") && (m3u8Name == null || l.equals("index.m3u8"))) {
                        m3u8Name = n;
                    }
                }
                Collections.sort(tsNames, NATURAL);
                if (m3u8Name == null && tsNames.isEmpty()) {
                    throw new IOException("文件夹里没有 .ts 或 .m3u8");
                }

                // 2. 决定要复制的文件
                List<String> need = new ArrayList<>();
                File m3u8File = null;
                if (m3u8Name != null) {
                    String text = readText(files.get(m3u8Name));
                    List<String> listed = parsePlaylist(text);
                    for (String n : listed) {
                        if (files.containsKey(n)) need.add(n);
                    }
                    if (need.isEmpty()) need = new ArrayList<>(tsNames);
                    copyTo(files.get(m3u8Name), new File(work, "index.m3u8"), null);
                    m3u8File = new File(work, "index.m3u8");
                    log("索引方式：使用 " + m3u8Name + "，共 " + need.size() + " 个切片");
                } else {
                    need = new ArrayList<>(tsNames);
                    log("索引方式：没有 m3u8，按文件名顺序拼接 " + need.size() + " 个切片");
                }
                if (need.isEmpty()) throw new IOException("没有可复制的切片文件");

                // 3. 复制到临时目录（SAF 的 content:// 不能直接喂给 ffmpeg）
                log("【2/5】复制切片到临时目录（共 " + need.size() + " 个）…");
                long total = 0;
                for (String n : need) {
                    Uri u = files.get(n);
                    if (u == null) continue;
                    total += copyTo(u, new File(work, n), null);
                }
                log("复制完成，共 " + (total / 1024 / 1024) + " MB");

                // 4. 生成命令
                String bin = resolveFfmpeg();
                File outTmp = new File(work, "out.mp4");
                List<String> cmd = new ArrayList<>();
                cmd.add(bin);
                cmd.add("-y");
                cmd.add("-hide_banner");
                if (m3u8File != null) {
                    cmd.add("-allowed_extensions");
                    cmd.add("ALL");
                    cmd.add("-i");
                    cmd.add(m3u8File.getAbsolutePath());
                } else {
                    File listFile = new File(work, "list.txt");
                    StringBuilder sb = new StringBuilder();
                    Collections.sort(need, NATURAL);
                    for (String n : need) sb.append("file '").append(n).append("'\n");
                    writeText(listFile, sb.toString());
                    cmd.add("-f");
                    cmd.add("concat");
                    cmd.add("-safe");
                    cmd.add("0");
                    cmd.add("-i");
                    cmd.add(listFile.getAbsolutePath());
                }
                cmd.add("-c");
                cmd.add("copy");
                cmd.add("-bsf:a");
                cmd.add("aac_adtstoasc");
                cmd.add("-movflags");
                cmd.add("+faststart");
                cmd.add(outTmp.getAbsolutePath());

                // 5. 执行
                log("【3/5】开始合成…");
                int code = runProcess(cmd);
                if (code != 0 || !outTmp.exists() || outTmp.length() < 1024) {
                    throw new IOException("ffmpeg 退出码 " + code + "，未生成有效输出");
                }
                log("合成完成，临时文件 " + (outTmp.length() / 1024 / 1024) + " MB");

                log("【4/5】保存到 内部存储/Download …");
                String name = userOut.isEmpty() ? dirName : safeName(userOut);
                if (!name.toLowerCase().endsWith(".mp4")) name = name + ".mp4";
                Uri saved = saveToDownloads(outTmp, name, (msg, pct) -> {
                    setPct(pct);
                    if (pct % 25 == 0) log(msg);
                });

                log("【5/5】清理临时文件…");
                deleteRecursive(work);

                setPct(100);
                log("✅ 全部完成：" + saved);
                toast("合成完成，已保存到 Download/" + name);
            } catch (Exception e) {
                log("× 失败：" + e);
                toast("失败：" + e.getMessage());
            } finally {
                running = false;
                busy(false);
            }
        }).start();
    }

    // -------------------------------------------------------------- ffmpeg

    private File extractFfmpeg() throws IOException {
        File f = new File(getFilesDir(), "ffmpeg");
        long assetLen = -1;
        try {
            assetLen = getAssets().openFd("ffmpeg").getLength();
        } catch (Exception ignored) {
        }
        if (!f.exists() || (assetLen > 0 && f.length() != assetLen)) {
            log("首次运行：正在释放内置 ffmpeg（约 15 MB）…");
            try (InputStream is = new BufferedInputStream(getAssets().open("ffmpeg"), 1 << 16);
                 OutputStream os = new BufferedOutputStream(new FileOutputStream(f), 1 << 16)) {
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
            }
        }
        if (!f.exists()) throw new IOException("APK 内没有内置 ffmpeg（asset 缺失）");
        f.setReadable(true, true);
        f.setExecutable(true, false);
        return f;
    }

    private boolean canRun(String path) {
        try {
            List<String> cmd = new ArrayList<>();
            cmd.add(path);
            cmd.add("-version");
            String out = execCapture(cmd);
            return out != null && out.contains("ffmpeg version");
        } catch (Exception e) {
            return false;
        }
    }

    /** 优先用应用数据目录里的副本；若被系统禁止执行，退回 lib 目录里的副本 */
    private String resolveFfmpeg() throws IOException {
        File f = extractFfmpeg();
        if (canRun(f.getAbsolutePath())) return f.getAbsolutePath();

        File lib = new File(getApplicationInfo().nativeLibraryDir, "libffmpeg.so");
        if (lib.exists() && canRun(lib.getAbsolutePath())) return lib.getAbsolutePath();

        throw new IOException("内置 ffmpeg 无法执行（" + f + " / " + lib + "）");
    }

    private String execCapture(List<String> cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line).append('\n');
        }
        p.waitFor();
        return sb.toString();
    }

    private int runProcess(List<String> cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        long last = 0;
        int shown = 0;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
            String line;
            while ((line = br.readLine()) != null) {
                long now = System.currentTimeMillis();
                if (now - last > 800 && line.trim().length() > 0) {
                    last = now;
                    String s = line.length() > 160 ? line.substring(0, 160) : line;
                    log("  ffmpeg> " + s.trim());
                    int pct = parseTimePercent(s);
                    if (pct > 0 && pct <= 99) setPct(pct);
                }
            }
        }
        return p.waitFor();
    }

    /** 从 "frame= 1234 ... time=00:01:23.45 ..." 里粗略换算进度（按 15 分钟上限估） */
    private int parseTimePercent(String s) {
        int i = s.indexOf("time=");
        if (i < 0) return -1;
        String t = s.substring(i + 5, Math.min(s.length(), i + 17)).trim();
        String[] p = t.split(":");
        if (p.length < 3) return -1;
        try {
            int h = Integer.parseInt(p[0].trim());
            int m = Integer.parseInt(p[1].trim());
            double sec = Double.parseDouble(p[2].trim());
            double total = h * 3600 + m * 60 + sec;
            double est = Math.max(600, total); // 只是进度条参考
            return (int) Math.min(99, total / est * 100);
        } catch (Exception e) {
            return -1;
        }
    }

    // -------------------------------------------------------------- 文件工具

    private String readText(Uri uri) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (InputStream is = getContentResolver().openInputStream(uri);
             BufferedReader br = new BufferedReader(new InputStreamReader(is))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line).append('\n');
        }
        return sb.toString();
    }

    private void writeText(File f, String text) throws IOException {
        try (OutputStream os = new FileOutputStream(f)) {
            os.write(text.getBytes("UTF-8"));
        }
    }

    /** 从 m3u8 文本里取出切片文件名（忽略注释和远程地址） */
    private List<String> parsePlaylist(String text) {
        List<String> out = new ArrayList<>();
        for (String raw : text.split("\r?\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            if (line.contains("://")) continue;
            int q = line.indexOf('?');
            if (q >= 0) line = line.substring(0, q);
            int s = line.lastIndexOf('/');
            if (s >= 0) line = line.substring(s + 1);
            if (!line.isEmpty()) out.add(line);
        }
        return out;
    }

    private long copyTo(Uri src, File dst, Progress cb) throws IOException {
        long written = 0;
        try (InputStream is = new BufferedInputStream(
                getContentResolver().openInputStream(src), 1 << 16);
             OutputStream os = new BufferedOutputStream(new FileOutputStream(dst), 1 << 16)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = is.read(buf)) > 0) {
                os.write(buf, 0, n);
                written += n;
            }
        }
        return written;
    }

    private Uri saveToDownloads(File src, String fileName, Progress cb) throws IOException {
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
            cv.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
            cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            cv.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri uri = getContentResolver()
                    .insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
            if (uri == null) throw new IOException("MediaStore 插入失败");
            long total = src.length();
            long done = 0;
            try (InputStream is = new BufferedInputStream(new FileInputStream(src), 1 << 16);
                 OutputStream os = new BufferedOutputStream(
                         getContentResolver().openOutputStream(uri), 1 << 16)) {
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = is.read(buf)) > 0) {
                    os.write(buf, 0, n);
                    done += n;
                    if (cb != null) {
                        int pct = (int) (done * 100 / Math.max(1, total));
                        cb.on("写入 Download：" + pct + "%", pct);
                    }
                }
            }
            ContentValues done1 = new ContentValues();
            done1.put(MediaStore.MediaColumns.IS_PENDING, 0);
            getContentResolver().update(uri, done1, null, null);
            return uri;
        } else {
            File dir = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS);
            if (!dir.exists()) dir.mkdirs();
            File dst = new File(dir, fileName);
            if (dst.exists()) dst.delete();
            try (InputStream is = new BufferedInputStream(new FileInputStream(src), 1 << 16);
                 OutputStream os = new BufferedOutputStream(new FileOutputStream(dst), 1 << 16)) {
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
            }
            return Uri.fromFile(dst);
        }
    }

    private String safeName(String s) {
        if (s == null) return "output";
        String r = s.replaceAll("[\\\\/:*?\"<>|\\s]+", "_").trim();
        if (r.isEmpty()) r = "output";
        return r;
    }

    private void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRecursive(k);
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}