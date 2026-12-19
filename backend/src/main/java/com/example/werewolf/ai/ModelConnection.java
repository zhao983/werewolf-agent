package com.example.werewolf.ai;

import java.net.URI;

/** 模型列表不要求先选择模型；与对局配置共用连接地址和密钥校验。 */
public record ModelConnection(String baseUrl, String apiKey) {
    public ModelConnection {
        baseUrl = baseUrl == null ? "" : baseUrl.strip();
        apiKey = apiKey == null ? "" : apiKey.strip();
        if (baseUrl.isEmpty() || baseUrl.length() > 4096 || apiKey.length() > 8192
                || apiKey.contains("\r") || apiKey.contains("\n"))
            throw new IllegalArgumentException("请检查模型服务地址和 API Key 的格式与长度");
        URI uri;
        try { uri = URI.create(baseUrl); }
        catch (IllegalArgumentException ignored) { throw invalidAddress(); }
        if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) || uri.getHost() == null
                || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null)
            throw invalidAddress();
        String host = uri.getHost();
        boolean loopback = "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host)
                || "::1".equals(host) || "[::1]".equals(host);
        if ("http".equals(uri.getScheme()) && !apiKey.isBlank() && !loopback)
            throw new IllegalArgumentException("带 API Key 的远程模型服务必须使用 HTTPS");
    }
    private static IllegalArgumentException invalidAddress() {
        // 不包含异常原文或地址，防止输入中的账号、密钥或查询参数被回显。
        return new IllegalArgumentException("Base URL 必须是有效的 HTTP(S) 服务根地址，不能包含账号、查询参数或片段");
    }
}
