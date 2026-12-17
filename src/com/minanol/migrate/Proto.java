package com.minanol.migrate;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;

/** 线协议常量与工具。 */
public class Proto {
    public static final int PORT_CONTROL = 45678;
    public static final int[] PORTS_DATA = {45679, 45680};

    /** 逐字节读一行，避免 BufferedInputStream 预读吃掉后面的二进制流。 */
    public static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream(256);
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') {
                b.write(c);
                if (b.size() > 131072) throw new IOException("line too long");
            }
        }
        if (c == -1 && b.size() == 0) return null;
        return new String(b.toByteArray(), "UTF-8");
    }

    public static void sendLine(OutputStream out, JSONObject o) throws IOException {
        out.write((o.toString() + "\n").getBytes("UTF-8"));
        out.flush();
    }

    public static void sendLine(OutputStream out, String s) throws IOException {
        out.write((s + "\n").getBytes("UTF-8"));
        out.flush();
    }

    public static String fmt(long b) {
        if (b < 0) return "?";
        if (b >= 1073741824L) return String.format(Locale.US, "%.2f GiB", b / 1073741824.0);
        if (b >= 1048576L) return String.format(Locale.US, "%.1f MiB", b / 1048576.0);
        if (b >= 1024L) return String.format(Locale.US, "%.0f KiB", b / 1024.0);
        return b + " B";
    }

    public static String tail(String s, int n) {
        if (s == null) return "";
        s = s.replace('\n', ' ').trim();
        return s.length() <= n ? s : s.substring(s.length() - n);
    }
}
