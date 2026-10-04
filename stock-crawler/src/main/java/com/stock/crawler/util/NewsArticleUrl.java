package com.stock.crawler.util;

import java.net.URI;

/** Resolves public article links instead of provider-internal document identifiers. */
public final class NewsArticleUrl {
    private NewsArticleUrl() {
    }

    public static String publicHttpUrl(String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        try {
            URI uri = URI.create(value.trim());
            String scheme = uri.getScheme();
            if (!("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme))
                    || uri.getHost() == null || uri.getUserInfo() != null
                    || "dps.baidu.com".equalsIgnoreCase(uri.getHost())) {
                return "";
            }
            return uri.toString();
        } catch (IllegalArgumentException ex) {
            return "";
        }
    }

    public static String eastMoney(String url, String code) {
        String direct = publicHttpUrl(url);
        if (!direct.isEmpty()) {
            return direct;
        }
        return code != null && code.matches("[0-9]{18}")
                ? "https://finance.eastmoney.com/a/" + code + ".html"
                : "";
    }

    public static String baidu(String thirdUrl, String loc) {
        String direct = publicHttpUrl(thirdUrl);
        return direct.isEmpty() ? publicHttpUrl(loc) : direct;
    }
}
