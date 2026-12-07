package com.mingyue.tvcast;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 找电视 + 发 UPnP 指令。只用最朴素的 socket，不依赖第三方库。 */
public class Dlna {

    public static class Device {
        public String name = "";
        public String addr = "";
        public String location = "";
        public String controlUrl = "";
        public String udn = "";

        public String label() {
            return addr + (name.isEmpty() ? "" : "  " + name);
        }
    }

    /** 手机在局域网里的 IPv4（跳过蜂窝和隧道） */
    public static String localIp() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> en =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (en.hasMoreElements()) {
                java.net.NetworkInterface ni = en.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                String n = ni.getName();
                if (n.startsWith("rmnet") || n.startsWith("tun") || n.startsWith("dummy")) continue;
                java.util.Enumeration<java.net.InetAddress> a = ni.getInetAddresses();
                while (a.hasMoreElements()) {
                    java.net.InetAddress ia = a.nextElement();
                    if (ia instanceof java.net.Inet4Address && !ia.isLoopbackAddress()) {
                        return ia.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static final String MSEARCH =
            "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\n"
                    + "MAN: \"ssdp:discover\"\r\nMX: 2\r\n"
                    + "ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n";

    /** 局域网里找所有能投屏的设备：组播 + 逐个单播扫一遍（有些热点不放组播） */
    public static List<Device> discover(int waitMs) {
        Set<String> found = new LinkedHashSet<>();
        byte[] data = MSEARCH.getBytes();

        // 1) 组播
        DatagramSocket sock = null;
        try {
            String ip = localIp();
            if (ip != null) sock = new DatagramSocket(new java.net.InetSocketAddress(ip, 0));
            else sock = new DatagramSocket();
            sock.setBroadcast(true);
            sock.setSoTimeout(500);
            sock.send(new DatagramPacket(data, data.length,
                    InetAddress.getByName("239.255.255.250"), 1900));
            long end = System.currentTimeMillis() + waitMs / 2;
            byte[] buf = new byte[8192];
            while (System.currentTimeMillis() < end) {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try {
                    sock.receive(p);
                } catch (java.net.SocketTimeoutException e) {
                    continue;
                }
                String loc = header(new String(p.getData(), 0, p.getLength(), "UTF-8"), "LOCATION");
                if (loc != null) found.add(loc);
            }
        } catch (Exception ignored) {
        } finally {
            if (sock != null) sock.close();
        }

        // 2) 单播扫整个 /24
        final String myIp = localIp();
        if (myIp != null && myIp.lastIndexOf('.') > 0) {
            final String prefix = myIp.substring(0, myIp.lastIndexOf('.') + 1);
            final Set<String> hits = java.util.Collections.synchronizedSet(new LinkedHashSet<String>());
            List<Thread> ts = new ArrayList<>();
            for (int i = 1; i < 255; i++) {
                final int host = i;
                Thread t = new Thread(new Runnable() {
                    public void run() {
                        DatagramSocket ds = null;
                        try {
                            ds = new DatagramSocket();
                            ds.setSoTimeout(400);
                            InetAddress target = InetAddress.getByName(prefix + host);
                            ds.send(new DatagramPacket(data, data.length, target, 1900));
                            byte[] b = new byte[4096];
                            DatagramPacket p = new DatagramPacket(b, b.length);
                            ds.receive(p);
                            String loc = header(new String(p.getData(), 0, p.getLength(), "UTF-8"), "LOCATION");
                            if (loc != null) hits.add(loc);
                        } catch (Exception ignored) {
                        } finally {
                            if (ds != null) ds.close();
                        }
                    }
                });
                t.setDaemon(true);
                ts.add(t);
                t.start();
                if (ts.size() >= 64) {
                    for (Thread x : ts) {
                        try { x.join(50); } catch (Exception ignored) {}
                    }
                    ts.clear();
                }
            }
            for (Thread x : ts) {
                try { x.join(50); } catch (Exception ignored) {}
            }
            found.addAll(hits);
        }

        List<Device> out = new ArrayList<>();
        for (String loc : found) {
            Device d = load(loc);
            if (d != null && d.controlUrl != null) out.add(d);
        }
        return out;
    }

    /** 直接朝一个地址问一句（知道 IP 时最省事） */
    public static Device probe(String ip) {
        DatagramSocket ds = null;
        try {
            ds = new DatagramSocket();
            ds.setSoTimeout(1200);
            byte[] data = MSEARCH.getBytes();
            ds.send(new DatagramPacket(data, data.length, InetAddress.getByName(ip), 1900));
            byte[] b = new byte[4096];
            DatagramPacket p = new DatagramPacket(b, b.length);
            ds.receive(p);
            String loc = header(new String(p.getData(), 0, p.getLength(), "UTF-8"), "LOCATION");
            return loc == null ? null : load(loc);
        } catch (Exception e) {
            return null;
        } finally {
            if (ds != null) ds.close();
        }
    }

    private static String header(String resp, String key) {
        for (String line : resp.split("\r\n")) {
            int i = line.indexOf(':');
            if (i > 0 && line.substring(0, i).trim().equalsIgnoreCase(key)) {
                return line.substring(i + 1).trim();
            }
        }
        return null;
    }

    /** 拉设备描述，拿 AVTransport 的控制地址 */
    public static Device load(String location) {
        try {
            String xml = httpGet(location, 6000);
            Device d = new Device();
            d.location = location;
            d.addr = new URL(location).getHost();
            d.name = tag(xml, "friendlyName");
            d.udn = tag(xml, "UDN");
            Matcher m = Pattern.compile(
                    "<serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>"
                            + ".*?<controlURL>([^<]+)</controlURL>", Pattern.DOTALL).matcher(xml);
            if (m.find()) {
                String cu = m.group(1).trim();
                if (cu.startsWith("http")) {
                    d.controlUrl = cu;
                } else {
                    URL base = new URL(location);
                    String path = cu.startsWith("/") ? cu : "/" + cu;
                    d.controlUrl = base.getProtocol() + "://" + base.getAuthority() + path;
                }
                return d;
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String tag(String xml, String name) {
        Matcher m = Pattern.compile("<" + name + ">([^<]*)</" + name + ">").matcher(xml);
        return m.find() ? m.group(1).trim() : "";
    }

    public static String httpGet(String url, int timeoutMs) throws IOException {
        URL u = new URL(url);
        Socket s = new Socket();
        s.connect(new InetSocketAddress(u.getHost(), u.getPort() < 0 ? 80 : u.getPort()), timeoutMs);
        s.setSoTimeout(timeoutMs);
        String path = u.getFile().isEmpty() ? "/" : u.getFile();
        OutputStream o = s.getOutputStream();
        o.write(("GET " + path + " HTTP/1.1\r\nHost: " + u.getAuthority()
                + "\r\nConnection: close\r\n\r\n").getBytes("UTF-8"));
        o.flush();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        InputStream in = s.getInputStream();
        byte[] b = new byte[8192];
        int n;
        while ((n = in.read(b)) > 0) bos.write(b, 0, n);
        s.close();
        String all = new String(bos.toByteArray(), "UTF-8");
        int i = all.indexOf("\r\n\r\n");
        return i >= 0 ? all.substring(i + 4) : all;
    }

    private static String soap(String controlUrl, String action, String body) {
        try {
            URL u = new URL(controlUrl);
            String env = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                    + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                    + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>"
                    + "<u:" + action + " xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">"
                    + body + "</u:" + action + "></s:Body></s:Envelope>";
            byte[] data = env.getBytes("UTF-8");
            Socket s = new Socket();
            s.connect(new InetSocketAddress(u.getHost(), u.getPort()), 6000);
            s.setSoTimeout(10000);
            String path = u.getFile().isEmpty() ? "/" : u.getFile();
            OutputStream o = s.getOutputStream();
            o.write(("POST " + path + " HTTP/1.1\r\nHost: " + u.getAuthority()
                    + "\r\nContent-Type: text/xml; charset=\"utf-8\""
                    + "\r\nSOAPACTION: \"urn:schemas-upnp-org:service:AVTransport:1#" + action + "\""
                    + "\r\nContent-Length: " + data.length
                    + "\r\nConnection: close\r\n\r\n").getBytes("UTF-8"));
            o.write(data);
            o.flush();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            InputStream in = s.getInputStream();
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) bos.write(b, 0, n);
            s.close();
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Exception e) {
            return "ERR " + e;
        }
    }

    private static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    public static String setUri(Device d, String url, String mime, String title) {
        String meta = "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" "
                + "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" "
                + "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">"
                + "<item id=\"0\" parentID=\"-1\" restricted=\"1\"><dc:title>" + esc(title)
                + "</dc:title><upnp:class>object.item.videoItem</upnp:class>"
                + "<res protocolInfo=\"http-get:*:" + mime + ":*\">" + esc(url)
                + "</res></item></DIDL-Lite>";
        return soap(d.controlUrl, "SetAVTransportURI",
                "<InstanceID>0</InstanceID><CurrentURI>" + esc(url) + "</CurrentURI>"
                        + "<CurrentURIMetaData>" + esc(meta) + "</CurrentURIMetaData>");
    }

    public static String play(Device d) {
        return soap(d.controlUrl, "Play", "<InstanceID>0</InstanceID><Speed>1</Speed>");
    }

    public static String stop(Device d) {
        return soap(d.controlUrl, "Stop", "<InstanceID>0</InstanceID>");
    }

    public static String state(Device d) {
        String r = soap(d.controlUrl, "GetTransportInfo", "<InstanceID>0</InstanceID>");
        Matcher m = Pattern.compile("<CurrentTransportState>([^<]*)</CurrentTransportState>").matcher(r);
        return m.find() ? m.group(1) : "";
    }

    public static boolean ok(String resp) {
        return resp != null && !resp.startsWith("ERR") && !resp.contains("<UPnPError");
    }

    /** 先停干净再换片子，否则电视会粘着上一条不放 */
    public static String push(Device d, String url, String mime, String title) {
        stop(d);
        for (int i = 0; i < 12; i++) {
            String st = state(d);
            if ("STOPPED".equals(st) || "NO_MEDIA_PRESENT".equals(st)) break;
            sleep(600);
        }
        String a = setUri(d, url, mime, title);
        boolean setOk = ok(a);
        sleep(900);
        play(d);
        for (int i = 0; i < 10; i++) {
            sleep(1000);
            String st = state(d);
            if ("PLAYING".equals(st)) return "OK:PLAYING";
            if ("STOPPED".equals(st) && i >= 3) {
                // 有的机型会自己停一下，再点一次
                play(d);
                sleep(1200);
                st = state(d);
                if ("PLAYING".equals(st)) return "OK:PLAYING";
            }
        }
        String st = state(d);
        if ("TRANSITIONING".equals(st) || "LG_TRANSITIONING".equals(st)) return "OK:" + st;
        return (setOk ? "" : "设置被拒 ") + st;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}
