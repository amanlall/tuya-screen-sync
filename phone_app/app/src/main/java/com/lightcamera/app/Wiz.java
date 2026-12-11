package com.lightcamera.app;

import org.json.JSONObject;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Philips WiZ bulbs: plain JSON over UDP port 38899, no account or key. */
final class Wiz {
    static final int PORT = 38899;
    private static final byte[] HELLO =
            "{\"method\":\"getPilot\",\"params\":{}}".getBytes(StandardCharsets.UTF_8);

    private Wiz() {}

    /** Send a command and return the bulb's reply for that method, or null. */
    static String request(String ip, String json, int timeoutMs, int tries) {
        String method;
        try {
            method = new JSONObject(json).optString("method");
        } catch (Exception e) {
            return null;
        }
        byte[] message = json.getBytes(StandardCharsets.UTF_8);
        try (DatagramSocket socket = new DatagramSocket()) {
            InetAddress address = InetAddress.getByName(ip);
            byte[] buffer = new byte[4096];
            for (int attempt = 0; attempt < tries; attempt++) {
                socket.send(new DatagramPacket(message, message.length, address, PORT));
                long end = System.currentTimeMillis() + timeoutMs;
                while (true) {
                    long left = end - System.currentTimeMillis();
                    if (left <= 0) break;
                    socket.setSoTimeout((int) left);
                    DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                    try {
                        socket.receive(packet);
                    } catch (SocketTimeoutException e) {
                        break;
                    }
                    String reply = new String(packet.getData(), 0, packet.getLength(), StandardCharsets.UTF_8);
                    try {
                        // An answer to an earlier, retried command is skipped.
                        if (method.equals(new JSONObject(reply).optString("method"))) return reply;
                    } catch (Exception ignored) {
                        // Not JSON: not ours.
                    }
                }
            }
        } catch (IOException e) {
            return null;
        }
        return null;
    }

    private static DatagramSocket sender;

    /** Send without waiting; the bulb's reply is ignored. */
    static synchronized void send(String ip, String json) {
        try {
            if (sender == null) sender = new DatagramSocket();
            byte[] message = json.getBytes(StandardCharsets.UTF_8);
            sender.send(new DatagramPacket(message, message.length, InetAddress.getByName(ip), PORT));
        } catch (IOException e) {
            if (sender != null) sender.close();
            sender = null;
        }
    }

    /**
     * Ask every bulb on the network. Broadcast first; many routers do not pass
     * broadcasts between their 2.4 GHz and 5 GHz Wi-Fi, so if nothing answers,
     * ask each address on the network one by one.
     */
    static List<String> discover() {
        List<InterfaceAddress> networks = networks();
        Set<String> found = new LinkedHashSet<>();
        for (InterfaceAddress network : networks) {
            List<InetAddress> targets = new ArrayList<>();
            try {
                targets.add(InetAddress.getByName("255.255.255.255"));
            } catch (IOException ignored) {
                // Cannot happen for a literal address.
            }
            if (network.getBroadcast() != null) targets.add(network.getBroadcast());
            found.addAll(ask(network.getAddress(), targets, 1000, 2));
        }
        if (found.isEmpty()) {
            for (InterfaceAddress network : networks) {
                found.addAll(ask(network.getAddress(), neighbours(network.getAddress()), 2000, 3));
            }
        }
        List<String> sorted = new ArrayList<>(found);
        Collections.sort(sorted);
        return sorted;
    }

    /** The phone's Wi-Fi address, e.g. 192.168.1.20, or null. */
    static String phoneAddress() {
        List<InterfaceAddress> networks = networks();
        return networks.isEmpty() ? null : networks.get(0).getAddress().getHostAddress();
    }

    /** IPv4 local networks, Wi-Fi first. Mobile data and VPNs are left out. */
    private static List<InterfaceAddress> networks() {
        List<InterfaceAddress> wifi = new ArrayList<>(), other = new ArrayList<>();
        try {
            for (NetworkInterface face : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!face.isUp() || face.isLoopback()) continue;
                String name = face.getName();
                if (name.startsWith("rmnet") || name.startsWith("tun") || name.startsWith("ccmni")) continue;
                for (InterfaceAddress address : face.getInterfaceAddresses()) {
                    InetAddress ip = address.getAddress();
                    if (!(ip instanceof Inet4Address) || !ip.isSiteLocalAddress()) continue;
                    (name.startsWith("wlan") ? wifi : other).add(address);
                }
            }
        } catch (IOException ignored) {
            // No network: nothing to list.
        }
        wifi.addAll(other);
        return wifi;
    }

    /** Every other address in the same x.y.z.0/24 block. */
    private static List<InetAddress> neighbours(InetAddress self) {
        byte[] bytes = self.getAddress();
        List<InetAddress> list = new ArrayList<>();
        for (int last = 1; last < 255; last++) {
            if ((bytes[3] & 0xff) == last) continue;
            byte[] other = bytes.clone();
            other[3] = (byte) last;
            try {
                list.add(InetAddress.getByAddress(other));
            } catch (IOException ignored) {
                // Four bytes is always valid.
            }
        }
        return list;
    }

    /** Send getPilot from one local address and collect who answers. */
    private static Set<String> ask(InetAddress local, List<InetAddress> targets, int waitMs, int attempts) {
        Set<String> found = new LinkedHashSet<>();
        try (DatagramSocket socket = new DatagramSocket(null)) {
            socket.setBroadcast(true);
            socket.bind(new InetSocketAddress(local, 0));
            byte[] buffer = new byte[4096];
            for (int attempt = 0; attempt < attempts; attempt++) {
                for (InetAddress target : targets) {
                    try {
                        socket.send(new DatagramPacket(HELLO, HELLO.length, target, PORT));
                    } catch (IOException ignored) {
                        // e.g. broadcast refused: try the others.
                    }
                }
                long end = System.currentTimeMillis() + waitMs;
                while (true) {
                    long left = end - System.currentTimeMillis();
                    if (left <= 0) break;
                    socket.setSoTimeout((int) left);
                    DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                    try {
                        socket.receive(packet);
                    } catch (SocketTimeoutException e) {
                        break;
                    }
                    String reply = new String(packet.getData(), 0, packet.getLength(), StandardCharsets.UTF_8);
                    if (reply.contains("\"result\"") && !packet.getAddress().equals(local)) {
                        found.add(packet.getAddress().getHostAddress());
                    }
                }
            }
        } catch (IOException ignored) {
            // This network cannot be used; the others may.
        }
        return found;
    }
}
