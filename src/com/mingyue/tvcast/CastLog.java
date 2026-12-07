package com.mingyue.tvcast;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** 日志：写应用缓存里，需要时导出到 Download，方便事后查 */
public class CastLog {

    private static File file;
    private static final Object LOCK = new Object();

    public static void init(Context ctx) {
        synchronized (LOCK) {
            if (file != null) return;
            File dir = new File(ctx.getCacheDir(), "logs");
            dir.mkdirs();
            file = new File(dir, "cast.log");
        }
    }

    public static void i(String tag, String msg) {
        write("INFO", tag, msg, null);
    }

    public static void e(String tag, String msg) {
        write("ERR", tag, msg, null);
    }

    public static void e(String tag, String msg, Throwable t) {
        write("ERR", tag, msg, t);
    }

    private static void write(String level, String tag, String msg, Throwable t) {
        synchronized (LOCK) {
            if (file == null) return;
            try {
                String ts = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
                StringBuilder sb = new StringBuilder();
                sb.append(ts).append(' ').append(level).append(" [").append(tag).append("] ")
                        .append(msg).append('\n');
                if (t != null) {
                    StringWriter sw = new StringWriter();
                    t.printStackTrace(new PrintWriter(sw));
                    sb.append(sw.toString()).append('\n');
                }
                // 太大就砍一半，别撑爆
                if (file.length() > 512 * 1024) {
                    File old = new File(file.getParentFile(), "cast.old.log");
                    if (old.exists()) old.delete();
                    file.renameTo(old);
                }
                FileOutputStream fo = new FileOutputStream(file, true);
                fo.write(sb.toString().getBytes("UTF-8"));
                fo.close();
            } catch (Exception ignored) {
            }
        }
    }

    public static String path() {
        return file == null ? "?" : file.getAbsolutePath();
    }

    public static String tail(int maxChars) {
        try {
            if (file == null || !file.exists()) return "(还没有日志)";
            java.io.RandomAccessFile raf = new java.io.RandomAccessFile(file, "r");
            long len = raf.length();
            long start = Math.max(0, len - maxChars);
            raf.seek(start);
            byte[] b = new byte[(int) (len - start)];
            raf.readFully(b);
            raf.close();
            return new String(b, "UTF-8");
        } catch (Exception e) {
            return "(读日志失败: " + e + ")";
        }
    }

    /** 导出到 Download，返回给用户看的位置 */
    public static String export(Context ctx) {
        try {
            String name = "tvcast-" + new SimpleDateFormat("MMdd-HHmm", Locale.US).format(new Date()) + ".log";
            String content = tail(400 * 1024);
            java.io.ByteArrayInputStream in =
                    new java.io.ByteArrayInputStream(content.getBytes("UTF-8"));

            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
                cv.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
                cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                ContentResolver cr = ctx.getContentResolver();
                Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri == null) return "导出失败：建不了文件";
                java.io.OutputStream os = cr.openOutputStream(uri);
                if (os == null) return "导出失败：写不了";
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
                os.close();
                in.close();
                return "Download/" + name;
            } else {
                File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                dir.mkdirs();
                File f = new File(dir, name);
                FileOutputStream fo = new FileOutputStream(f);
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) fo.write(buf, 0, n);
                fo.close();
                in.close();
                return f.getAbsolutePath();
            }
        } catch (Exception e) {
            return "导出失败：" + e;
        }
    }
}
