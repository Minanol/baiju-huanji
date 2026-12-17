package com.minanol.migrate;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.util.Collections;

/**
 * 建连工具：让 socket 从「能到达目标地址的那张网卡」出去。
 *
 * 背景：手机连上对端热点后，热点没有外网，系统默认网络仍然是移动数据；
 * 不绑定网络的话，新建 socket 会被路由到移动数据（源地址是 ccmni0 的 10.x），根本连不到热点里的对端。
 */
public class NetDial {

    /** 连接到 ip:port。优先把 socket 绑定到与目标同网段的网络（WiFi / 热点），否则回退为绑定同网段的本地源地址 */
    public static Socket dial(Context ctx, String ip, int port, int timeoutMs) throws IOException {
        Socket s = new Socket();
        try {
            prepare(ctx, s, ip);
        } catch (Exception ignored) {
        }
        try {
            s.connect(new InetSocketAddress(ip, port), timeoutMs);
            return s;
        } catch (IOException e) {
            try {
                s.close();
            } catch (Exception ignored) {
            }
            throw e;
        }
    }

    private static void prepare(Context ctx, Socket s, String ip) throws Exception {
        InetAddress target = InetAddress.getByName(ip);
        if (!(target instanceof Inet4Address)) return;
        ConnectivityManager cm = null;
        if (ctx != null) {
            try {
                cm = (ConnectivityManager) ctx.getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
            } catch (Exception ignored) {
            }
        }
        if (cm != null) {
            try {
                Network best = null;
                int bestLen = -1;
                for (Network n : cm.getAllNetworks()) {
                    LinkProperties lp = cm.getLinkProperties(n);
                    if (lp == null) continue;
                    for (LinkAddress la : lp.getLinkAddresses()) {
                        InetAddress local = la.getAddress();
                        if (!(local instanceof Inet4Address)) continue;
                        int len = la.getPrefixLength();
                        if (sameSubnet(local, target, len) && len > bestLen) {
                            best = n;
                            bestLen = len;
                        }
                    }
                }
                if (best != null) {
                    best.bindSocket(s);
                    return;
                }
            } catch (Exception ignored) {
            }
        }
        // 回退：热点网卡不一定出现在 ConnectivityManager 里，绑定同网段的本地地址同样能强制走该网卡
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (!(a instanceof Inet4Address)) continue;
                    if (sameSubnet(a, target, 24)) {
                        s.bind(new InetSocketAddress(a, 0));
                        return;
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static boolean sameSubnet(InetAddress a, InetAddress b, int prefix) {
        byte[] x = a.getAddress();
        byte[] y = b.getAddress();
        if (x.length != 4 || y.length != 4) return false;
        if (prefix <= 0) return true;
        if (prefix > 32) prefix = 32;
        long va = 0, vb = 0;
        for (int i = 0; i < 4; i++) {
            va = (va << 8) | (x[i] & 0xff);
            vb = (vb << 8) | (y[i] & 0xff);
        }
        long mask = prefix == 32 ? 0xffffffffL : (~0L << (32 - prefix)) & 0xffffffffL;
        return (va & mask) == (vb & mask);
    }
}
