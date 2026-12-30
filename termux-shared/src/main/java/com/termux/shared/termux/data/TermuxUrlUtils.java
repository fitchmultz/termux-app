package com.termux.shared.termux.data;

import java.util.LinkedHashSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class TermuxUrlUtils {

    public static Pattern URL_MATCH_REGEX;

    public static Pattern getUrlMatchRegex() {
        if (URL_MATCH_REGEX != null) return URL_MATCH_REGEX;

        StringBuilder regex_sb = new StringBuilder();

        regex_sb.append("(");                       // Begin first matching group.
        regex_sb.append("(?:");                     // Begin scheme group.
        regex_sb.append("dav|");                    // The DAV proto.
        regex_sb.append("dict|");                   // The DICT proto.
        regex_sb.append("dns|");                    // The DNS proto.
        regex_sb.append("file|");                   // File path.
        regex_sb.append("finger|");                 // The Finger proto.
        regex_sb.append("ftp(?:s?)|");              // The FTP proto.
        regex_sb.append("git|");                    // The Git proto.
        regex_sb.append("gemini|");                 // The Gemini proto.
        regex_sb.append("gopher|");                 // The Gopher proto.
        regex_sb.append("http(?:s?)|");             // The HTTP proto.
        regex_sb.append("imap(?:s?)|");             // The IMAP proto.
        regex_sb.append("irc(?:[6s]?)|");           // The IRC proto.
        regex_sb.append("ip[fn]s|");                // The IPFS proto.
        regex_sb.append("ldap(?:s?)|");             // The LDAP proto.
        regex_sb.append("pop3(?:s?)|");             // The POP3 proto.
        regex_sb.append("redis(?:s?)|");            // The Redis proto.
        regex_sb.append("rsync|");                  // The Rsync proto.
        regex_sb.append("rtsp(?:[su]?)|");          // The RTSP proto.
        regex_sb.append("sftp|");                   // The SFTP proto.
        regex_sb.append("smb(?:s?)|");              // The SAMBA proto.
        regex_sb.append("smtp(?:s?)|");             // The SMTP proto.
        regex_sb.append("svn(?:(?:\\+ssh)?)|");     // The Subversion proto.
        regex_sb.append("tcp|");                    // The TCP proto.
        regex_sb.append("telnet|");                 // The Telnet proto.
        regex_sb.append("tftp|");                   // The TFTP proto.
        regex_sb.append("udp|");                    // The UDP proto.
        regex_sb.append("vnc|");                    // The VNC proto.
        regex_sb.append("ws(?:s?)");                // The Websocket proto.
        regex_sb.append(")://");                    // End scheme group.
        regex_sb.append(")");                       // End first matching group.


        // Begin second matching group.
        regex_sb.append("(");

        // User name and/or password in format 'user:pass@' without catastrophic backtracking.
        regex_sb.append("(?:[^\\s:@/?#]++(?::[^\\s@/?#]*+)?@)?");

        // Begin host group.
        regex_sb.append("(?:");

        // Bracketed IPv6 literal with optional zone identifier (RFC 3986 / RFC 6874).
        regex_sb.append("\\[[0-9A-Fa-f:.]+(?:(?:%25|%)[A-Za-z0-9._~-]+)?\\]|");

        // IPv4 address (must not be a prefix of a longer domain label like 127.0.0.1.example.com).
        regex_sb.append("(?:(?:25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)\\.){3}(?:25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)(?![0-9A-Za-z.\\-])|");

        // Host name or domain (including single-character labels and numeric-looking labels).
        regex_sb.append("[a-z\\u00a1-\\uffff0-9]+(?:-+[a-z\\u00a1-\\uffff0-9]+)*(?:\\.[a-z\\u00a1-\\uffff0-9]+(?:-+[a-z\\u00a1-\\uffff0-9]+)*)*|");

        // Just path. Used in case of 'file://' scheme.
        regex_sb.append("/(?:[a-z\\u00a1-\\uffff0-9]+(?:-+[a-z\\u00a1-\\uffff0-9]+)*)");

        // End host group.
        regex_sb.append(")");

        // Port number.
        regex_sb.append("(?::\\d{1,5})?");

        // Resource path.
        regex_sb.append("(?:/[a-zA-Z0-9:@%\\-._~!$&()*+,;=/]*)?");

        // Optional query string (allowed directly after host/port without a preceding '/').
        regex_sb.append("(?:\\?[a-zA-Z0-9:@%\\-._~!$&()*+,;=?/]*)?");

        // Fragment.
        regex_sb.append("(?:#[a-zA-Z0-9:@%\\-._~!$&()*+,;=?/]*)?");

        // End second matching group.
        regex_sb.append(")");

        URL_MATCH_REGEX = Pattern.compile(
            regex_sb.toString(),
            Pattern.CASE_INSENSITIVE | Pattern.MULTILINE | Pattern.DOTALL);

        return URL_MATCH_REGEX;
    }

    public static LinkedHashSet<CharSequence> extractUrls(String text) {
        LinkedHashSet<CharSequence> urlSet = new LinkedHashSet<>();
        Matcher matcher = getUrlMatchRegex().matcher(text);

        while (matcher.find()) {
            urlSet.add(trimTrailingPunctuation(matcher.group()));
        }

        return urlSet;
    }

    private static String trimTrailingPunctuation(String url) {
        int len = url.length();
        int openParentheses = 0;
        boolean[] unmatchedCloseParen = null;
        for (int i = 0; i < len; i++) {
            char c = url.charAt(i);
            if (c == '(') {
                openParentheses++;
            } else if (c == ')') {
                if (openParentheses == 0) {
                    if (unmatchedCloseParen == null) unmatchedCloseParen = new boolean[len];
                    unmatchedCloseParen[i] = true;
                } else {
                    openParentheses--;
                }
            }
        }

        int end = len;
        while (end > 0) {
            char c = url.charAt(end - 1);
            if (".,;:!?*".indexOf(c) >= 0) {
                end--;
            } else if (c == ')' && unmatchedCloseParen != null && unmatchedCloseParen[end - 1]) {
                end--;
            } else if (c == '_') {
                end = stripUnmatchedTrailingUnderscores(url, end);
                if (end > 0 && url.charAt(end - 1) == '_') {
                    break;
                }
            } else {
                break;
            }
        }
        return url.substring(0, end);
    }

    private static int stripUnmatchedTrailingUnderscores(String url, int end) {
        if (end <= 0 || url.charAt(end - 1) != '_') return end;

        int trailingUnderscores = 0;
        int p = end;
        while (p > 0 && url.charAt(p - 1) == '_') {
            p--;
            trailingUnderscores++;
        }

        // Preserve symmetric dunder pairs (e.g., __init__ or foo__bar__) and boundary-delimited
        // single-underscore pairs (e.g., /_private_), while stripping unmatched trailing underscores.
        int tokenStart = p;
        while (tokenStart > 0) {
            char c = url.charAt(tokenStart - 1);
            if (Character.isLetterOrDigit(c) || c == '-') {
                tokenStart--;
            } else {
                break;
            }
        }

        int matched = 0;
        if (tokenStart < p) {
            int openingUnderscores = 0;
            int q = tokenStart;
            while (q > 0 && url.charAt(q - 1) == '_') {
                q--;
                openingUnderscores++;
            }
            boolean validOpening = openingUnderscores >= 2
                || (openingUnderscores == 1 && (q == 0 || !Character.isLetterOrDigit(url.charAt(q - 1))));
            if (validOpening) {
                matched = Math.min(openingUnderscores, trailingUnderscores);
            }
        }

        return end - (trailingUnderscores - matched);
    }

}
