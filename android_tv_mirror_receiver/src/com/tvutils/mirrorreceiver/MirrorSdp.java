package com.tvutils.mirrorreceiver;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** TVWR1's deliberately narrow Unified Plan profile. Native WebRTC still parses the full SDP. */
final class MirrorSdp {
    static final int MAX_BYTES = 96 * 1024;
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9!#$%&'*+.^_`{|}~-]{1,64}");
    private static final Pattern ATTRIBUTE = Pattern.compile("[a-z0-9-]+");
    private static final String[] TRANSPORT = {"fingerprint", "setup", "ice-pwd", "ice-ufrag"};
    private static final Pattern FINGERPRINT = Pattern.compile(
            "a=fingerprint:sha-256 (?:[a-fA-F0-9]{2}:){31}[a-fA-F0-9]{2}");
    private static final Pattern UFRAG = Pattern.compile("a=ice-ufrag:[a-zA-Z0-9+/]{4,256}");
    private static final Pattern PWD = Pattern.compile("a=ice-pwd:[a-zA-Z0-9+/]{22,256}");
    private static final Pattern PRINTABLE = Pattern.compile("[a-z]=[ -~]*");

    private MirrorSdp() {}

    static String offer(String sdp, String remoteIp) throws IOException {
        return offer(sdp, remoteIp, false);
    }

    static String offer(String sdp, String remoteIp, boolean appAudio) throws IOException {
        return validate(sdp, remoteIp, true, appAudio);
    }

    static String answer(String sdp, String localIp) throws IOException {
        return answer(sdp, localIp, false);
    }

    static String answer(String sdp, String localIp, boolean appAudio) throws IOException {
        return validate(sdp, localIp, false, appAudio);
    }

    // Only locally generated answers may be filtered. Never repair a received candidate/offer.
    private static String validate(String sdp, String ip, boolean offer, boolean appAudio) throws IOException {
        require(sdp.length() <= MAX_BYTES && sdp.startsWith("v=0\r\n") && (!appAudio || sdp.endsWith("\r\n")));
        String[] lines = sdp.split("\r\n", -1);
        require(lines.length > 1 && lines.length <= (appAudio ? 513 : 768));
        Section session = new Section();
        Section section = session;
        List<Section> sections = new ArrayList<>(2);
        int candidates = 0;
        StringBuilder result = new StringBuilder(sdp.length());
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty() && i == lines.length - 1) break;
            require(line.length() <= (appAudio ? 2048 : 4096) && PRINTABLE.matcher(line).matches());
            boolean media = !sections.isEmpty();
            if (line.startsWith("m=")) {
                require(sections.size() < (appAudio ? 2 : 1));
                String[] f = line.split(" ", -1);
                require(f.length >= 4 && f.length <= 131 && f[0].equals(media ? "m=audio" : "m=video")
                        && f[2].equals("UDP/TLS/RTP/SAVPF") && ((!f[1].startsWith("0") && number(f[1], 1, 65535))
                        || (media && offer && f[1].equals("0"))));
                for (int j = 3; j < f.length; j++) require(f[j].length() <= 3 && number(f[j], 0, 127));
                section = new Section();
                section.fields.putAll(session.fields);
                section.zeroPort = f[1].equals("0");
                sections.add(section);
            } else if (line.startsWith("c=")) {
                section.once("connection", "");
                if (offer) require(line.equals("c=IN IP4 " + ip) || line.equals("c=IN IP4 0.0.0.0"));
                else line = "c=IN IP4 " + ip;
            } else if (line.startsWith("a=")) {
                int colon = line.indexOf(':');
                String name = colon == -1 ? line.substring(2) : line.substring(2, colon);
                String value = colon == -1 ? "" : line.substring(colon + 1);
                require(ATTRIBUTE.matcher(name).matches());
                switch (name) {
                    case "group":
                        if (appAudio) {
                            require(!media);
                            section.once(name, value);
                        }
                        break;
                    case "mid":
                        if (appAudio) {
                            require(media && TOKEN.matcher(value).matches());
                            section.once(name, value);
                        }
                        break;
                    case "bundle-only":
                        if (appAudio) {
                            require(section.zeroPort && colon == -1);
                            section.once(name, "");
                        }
                        break;
                    case "msid": case "ssrc": case "ssrc-group":
                        require(media && (!appAudio || offer) && (!name.equals("ssrc-group") || sections.size() == 1));
                        section.trackAttribute(name, value);
                        break;
                    case "sendonly": case "recvonly": case "sendrecv": case "inactive":
                        require(media && colon == -1 && name.equals(offer ? "sendonly" : "recvonly"));
                        section.once("direction", "");
                        break;
                    case "fingerprint":
                        require(FINGERPRINT.matcher(line).matches());
                        section.once(name, value.toLowerCase(Locale.ROOT));
                        break;
                    case "setup":
                        require(offer ? value.equals("actpass") : (value.equals("active") || value.equals("passive")));
                        section.once(name, value);
                        break;
                    case "ice-ufrag": case "ice-pwd":
                        require((name.equals("ice-pwd") ? PWD : UFRAG).matcher(line).matches());
                        section.once(name, value);
                        break;
                    case "candidate":
                        require(media && !section.zeroPort && colon != -1);
                        if (!hostCandidate(line.substring(2), ip)) {
                            if (!offer) continue;
                            throw invalid();
                        }
                        require(++candidates <= 32);
                        section.candidates++;
                        if (appAudio) {
                            String[] parts = value.split(" ", -1);
                            for (int j = 8; j < parts.length; j += 2) {
                                if (parts[j].equals("ufrag")) section.candidateUfrags.add(parts[j + 1]);
                            }
                        }
                        break;
                    case "rtcp-mux":
                        require(media && colon == -1);
                        section.once(name, "");
                        break;
                    case "rtcp":
                        String[] parts = value.split(" ", -1);
                        require(media && (parts.length == 1 || parts.length == 4) && number(parts[0], 1, 65535));
                        section.once(name, "");
                        if (parts.length == 4) {
                            if (offer) require(parts[1].equals("IN") && parts[2].equals("IP4")
                                    && (parts[3].equals(ip) || parts[3].equals("0.0.0.0")));
                            else line = "a=rtcp:" + parts[0] + " IN IP4 " + ip;
                        }
                        break;
                    case "remote-candidates": case "ice-lite": case "crypto": case "key-mgmt":
                    case "dcmap": case "dcsa":
                        throw invalid();
                    default:
                        require(!name.startsWith("sctp"));
                }
            } else if (line.startsWith("k=")) throw invalid();
            result.append(line).append("\r\n");
        }
        require(sections.size() == (appAudio ? 2 : 1) && sections.get(0).candidates > 0);
        for (Section m : sections) {
            for (String key : TRANSPORT) require(m.fields.containsKey(key));
            require(m.fields.containsKey("direction") && m.fields.containsKey("connection")
                    && m.fields.containsKey("rtcp-mux") && m.zeroPort == m.fields.containsKey("bundle-only"));
            require(m.fid == null ? m.sources.size() <= 1 : m.sources.equals(m.fid));
            for (String u : m.candidateUfrags) require(u.equals(m.fields.get("ice-ufrag")));
        }
        if (appAudio) {
            Section video = sections.get(0);
            Section audio = sections.get(1);
            String v = video.fields.get("mid");
            String a = audio.fields.get("mid");
            require(v != null && a != null && !v.equals(a) && ("BUNDLE " + v + " " + a).equals(session.fields.get("group")));
            for (String key : TRANSPORT) require(video.fields.get(key).equals(audio.fields.get(key)));
            require(Collections.disjoint(video.sources, audio.sources) && (video.track == null || !video.track.equals(audio.track)));
        }
        require(result.length() <= MAX_BYTES);
        return result.toString();
    }

    // One primary SSRC (and its declared video RTX SSRC, if present). Cross-check
    // media-level MSID against all SSRC MSID and legacy stream/track labels.
    private static final class Section {
        final Map<String, String> fields = new HashMap<>();
        final Set<Long> sources = new HashSet<>();
        final Set<String> candidateUfrags = new HashSet<>();
        Set<Long> fid;
        String stream;
        String track;
        boolean zeroPort;
        int candidates;

        void once(String key, String value) throws IOException {
            require(fields.put(key, value) == null);
        }

        void trackAttribute(String name, String argument) throws IOException {
            String[] f = argument.split(" ", -1);
            if (name.equals("ssrc-group")) {
                require(fid == null && f.length == 3 && f[0].equals("FID")
                        && number(f[1], 0, 0xffffffffL) && number(f[2], 0, 0xffffffffL));
                fid = new HashSet<>();
                fid.add(Long.parseLong(f[1]));
                require(fid.add(Long.parseLong(f[2])));
                return;
            }
            String key = name;
            String value = argument;
            if (name.equals("ssrc")) {
                require(f.length >= 2 && number(f[0], 0, 0xffffffffL));
                sources.add(Long.parseLong(f[0]));
                String attribute = argument.substring(f[0].length() + 1);
                int colon = attribute.indexOf(':');
                require(colon > 0);
                key = attribute.substring(0, colon);
                value = attribute.substring(colon + 1);
                require(ATTRIBUTE.matcher(key).matches());
            } else {
                once("msid", value);
            }
            if (key.equals("msid") || key.equals("mslabel") || key.equals("label")) {
                String[] ids = value.split(" ", -1);
                require(ids.length <= (key.equals("msid") ? 2 : 1));
                for (String id : ids) require(TOKEN.matcher(id).matches());
                if (!key.equals("label")) {
                    require(stream == null || stream.equals(ids[0]));
                    stream = ids[0];
                }
                if (key.equals("label") || ids.length == 2) {
                    String id = ids[ids.length - 1];
                    require(track == null || track.equals(id));
                    track = id;
                }
            }
        }
    }

    // Candidate strings from libwebrtc omit "a=". Permit only known, non-routing extensions.
    static boolean hostCandidate(String candidate, String ip) {
        if (candidate == null || candidate.length() > 512) return false;
        String[] f = candidate.split(" ", -1);
        if (f.length < 8 || f.length > 18 || f.length % 2 != 0
                || !f[0].matches("candidate:[a-zA-Z0-9+/]{1,32}") || !f[1].equals("1")
                || !f[2].equalsIgnoreCase("udp") || !number(f[3], 1, 0xffffffffL)
                || !f[4].equals(ip) || !number(f[5], 1, 65535)
                || !f[6].equals("typ") || !f[7].equals("host")) return false;
        Set<String> seen = new HashSet<>();
        for (int j = 8; j < f.length; j += 2) {
            if (!seen.add(f[j])) return false;
            if (f[j].equals("ufrag")) {
                if (!f[j + 1].matches("[a-zA-Z0-9+/]{4,256}")) return false;
            } else if (!(f[j].equals("generation") || f[j].equals("network-id")
                    || f[j].equals("network-cost")) || !number(f[j + 1], 0, 0xffffffffL)) {
                return false;
            }
        }
        return true;
    }

    private static boolean number(String value, long min, long max) {
        if (!value.matches("[0-9]{1,10}")) return false;
        long n = Long.parseLong(value);
        return n >= min && n <= max;
    }

    private static void require(boolean condition) throws IOException {
        if (!condition) throw invalid();
    }

    private static IOException invalid() {
        return new IOException("Incompatible video description");
    }
}
