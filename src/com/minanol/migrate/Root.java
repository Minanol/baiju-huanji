package com.minanol.migrate;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.TimeUnit;

/**
 * 通过 su 执行 root 命令的小工具。
 *
 * 注意：KernelSU / SukiSU 默认把 App 的 root 进程放在「隔离挂载命名空间」里，
 * 其中 /data/data 被 tmpfs 盖住，只能看到自己的和一个白名单应用的目录。
 * 因此统一加 --mount-master 在全局挂载命名空间执行（Magisk 同样支持该参数）。
 */
public class Root {

    public static class Res {
        public int rc = -1;
        public String out = "";
        public String err = "";
        public boolean timedOut = false;

        public boolean ok() {
            return rc == 0;
        }
    }

    private static volatile int mode = 0; // 0 未探测, 1 支持 --mount-master, 2 普通 su

    private static synchronized void detect() {
        if (mode != 0) return;
        Res r = execRaw(new String[]{"su", "--mount-master", "-c", "echo WBMIG_OK"}, 25);
        mode = r.out.contains("WBMIG_OK") ? 1 : 2;
    }

    public static String[] suCmd(String cmd) {
        detect();
        if (mode == 1) return new String[]{"su", "--mount-master", "-c", cmd};
        return new String[]{"su", "-c", cmd};
    }

    public static Process start(String cmd) throws IOException {
        return new ProcessBuilder(suCmd(cmd)).start();
    }

    public static Res exec(String cmd) {
        return exec(cmd, 120);
    }

    public static Res exec(String cmd, int timeoutSec) {
        detect();
        return execRaw(suCmd(cmd), timeoutSec);
    }

    /** 把 input 写入命令标准输入并读取输出（用于 sqlite3 批量导入 SQL） */
    public static Res execStdin(String cmd, String input, int timeoutSec) {
        detect();
        Res r = new Res();
        Process p = null;
        try {
            p = new ProcessBuilder(suCmd(cmd)).start();
            final InputStream is = p.getInputStream();
            final InputStream es = p.getErrorStream();
            final ByteArrayOutputStream ob = new ByteArrayOutputStream();
            final ByteArrayOutputStream eb = new ByteArrayOutputStream();
            Thread t1 = new Thread(() -> pump(is, ob));
            Thread t2 = new Thread(() -> pump(es, eb));
            t1.start();
            t2.start();
            try {
                OutputStream os = p.getOutputStream();
                os.write(input == null ? new byte[0] : input.getBytes("UTF-8"));
                os.flush();
                os.close();
            } catch (Exception ignored) {
            }
            boolean done = p.waitFor(timeoutSec, TimeUnit.SECONDS);
            if (!done) {
                r.timedOut = true;
                p.destroyForcibly();
            }
            t1.join(3000);
            t2.join(3000);
            r.out = new String(ob.toByteArray(), "UTF-8").trim();
            r.err = new String(eb.toByteArray(), "UTF-8").trim();
            r.rc = done ? p.exitValue() : -9;
        } catch (Exception e) {
            r.err = String.valueOf(e);
        } finally {
            if (p != null) {
                try {
                    p.destroy();
                } catch (Exception ignored) {
                }
            }
        }
        return r;
    }

    private static Res execRaw(String[] argv, int timeoutSec) {
        Res r = new Res();
        Process p = null;
        try {
            p = new ProcessBuilder(argv).start();
            try {
                p.getOutputStream().close();
            } catch (Exception ignored) {
            }
            final InputStream is = p.getInputStream();
            final InputStream es = p.getErrorStream();
            final ByteArrayOutputStream ob = new ByteArrayOutputStream();
            final ByteArrayOutputStream eb = new ByteArrayOutputStream();
            Thread t1 = new Thread(() -> pump(is, ob));
            Thread t2 = new Thread(() -> pump(es, eb));
            t1.start();
            t2.start();
            boolean done = p.waitFor(timeoutSec, TimeUnit.SECONDS);
            if (!done) {
                r.timedOut = true;
                p.destroyForcibly();
            }
            t1.join(3000);
            t2.join(3000);
            r.out = new String(ob.toByteArray(), "UTF-8").trim();
            r.err = new String(eb.toByteArray(), "UTF-8").trim();
            r.rc = done ? p.exitValue() : -9;
        } catch (Exception e) {
            r.err = String.valueOf(e);
        } finally {
            if (p != null) {
                try {
                    p.destroy();
                } catch (Exception ignored) {
                }
            }
        }
        return r;
    }

    static void pump(InputStream in, ByteArrayOutputStream out) {
        byte[] b = new byte[8192];
        int n;
        try {
            while ((n = in.read(b)) > 0) out.write(b, 0, n);
        } catch (Exception ignored) {
        }
    }

    /** 后台把流倒入缓冲（限制大小，防止 tar 警告刷爆内存） */
    public static Thread drain(final InputStream in, final ByteArrayOutputStream out, final int cap) {
        Thread t = new Thread(() -> {
            byte[] b = new byte[8192];
            int n;
            try {
                while ((n = in.read(b)) > 0) {
                    int room = cap - out.size();
                    if (room > 0) out.write(b, 0, Math.min(room, n));
                }
            } catch (Exception ignored) {
            }
        });
        t.setDaemon(true);
        t.start();
        return t;
    }
}
