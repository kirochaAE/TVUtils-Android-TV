package com.tvutils.mirrorreceiver;

import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;

import java.net.Inet4Address;
import java.net.InetAddress;

/** A directly attached private IPv4 link. Never listen on a wildcard or resolve a hostname. */
final class LanInterface {
    final Network network;
    final Inet4Address address;
    final boolean ethernet;
    private final int prefix;

    private LanInterface(Network network, LinkAddress link, boolean ethernet) {
        this.network = network;
        address = (Inet4Address) link.getAddress();
        prefix = link.getPrefixLength();
        this.ethernet = ethernet;
    }

    static LanInterface current(ConnectivityManager cm) {
        Network network = cm.getActiveNetwork();
        if (network == null) return null;
        NetworkCapabilities caps = cm.getNetworkCapabilities(network);
        LinkProperties links = cm.getLinkProperties(network);
        if (caps == null || links == null || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                || caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return null;
        boolean ethernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET);
        if (!ethernet && !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null;
        for (LinkAddress link : links.getLinkAddresses()) {
            if (privateV4(link.getAddress()) && link.getPrefixLength() > 0
                    && link.getPrefixLength() <= 30) {
                return new LanInterface(network, link, ethernet);
            }
        }
        return null;
    }

    boolean isCurrent(ConnectivityManager cm) {
        LanInterface now = current(cm);
        return now != null && network.equals(now.network) && address.equals(now.address)
                && prefix == now.prefix && ethernet == now.ethernet;
    }

    boolean admits(InetAddress remote) {
        if (!privateV4(remote) || remote.equals(address)) return false;
        int mask = -1 << (32 - prefix);
        int ip = bits(remote);
        int host = ip & ~mask;
        return (ip & mask) == (bits(address) & mask) && host != 0 && host != ~mask;
    }

    private static boolean privateV4(InetAddress addr) {
        if (!(addr instanceof Inet4Address)) return false;
        int ip = bits(addr);
        return (ip >>> 24) == 10 || (ip >>> 20) == 0xac1 || (ip >>> 16) == 0xc0a8;
    }

    private static int bits(InetAddress addr) {
        byte[] a = addr.getAddress();
        return ((a[0] & 255) << 24) | ((a[1] & 255) << 16) | ((a[2] & 255) << 8) | (a[3] & 255);
    }
}
