package cn.foliagepeer.sharemanager.service;

import java.util.ArrayList;

/**
 * 分享路径与媒体类型纯工具方法（文件物理存储已迁移至 Halo 附件库）。
 */
public final class ShareFileStorage {

    private ShareFileStorage() {
    }

    public static String sanitizeRelPath(String raw) {
        if (raw == null) {
            return null;
        }
        var value = raw.replace('\\', '/');
        var segments = value.split("/");
        var normalized = new ArrayList<String>();
        for (var segment : segments) {
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }
            if ("..".equals(segment) || segment.length() > 255) {
                return null;
            }
            normalized.add(segment);
        }
        if (normalized.isEmpty()) {
            return null;
        }
        var result = String.join("/", normalized);
        return result.length() > 1000 ? null : result;
    }

    public static String mediaTypeFor(String fileName) {
        if (fileName == null) {
            return "application/octet-stream";
        }
        var dot = fileName.lastIndexOf('.');
        if (dot < 0) {
            return "application/octet-stream";
        }
        var ext = fileName.substring(dot + 1).toLowerCase();
        return switch (ext) {
            case "txt", "md", "log" -> "text/plain";
            case "html", "htm" -> "text/html";
            case "css" -> "text/css";
            case "js" -> "application/javascript";
            case "json" -> "application/json";
            case "xml" -> "application/xml";
            case "pdf" -> "application/pdf";
            case "zip" -> "application/zip";
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "gif" -> "image/gif";
            case "svg" -> "image/svg+xml";
            case "webp" -> "image/webp";
            case "mp3" -> "audio/mpeg";
            case "mp4" -> "video/mp4";
            case "doc" -> "application/msword";
            case "docx" ->
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "xls" -> "application/vnd.ms-excel";
            case "xlsx" ->
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            case "ppt" -> "application/vnd.ms-powerpoint";
            case "pptx" ->
                "application/vnd.openxmlformats-officedocument.presentationml.presentation";
            default -> "application/octet-stream";
        };
    }
}
