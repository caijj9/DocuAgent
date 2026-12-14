package com.docuagent.docuagent.config;

import java.io.IOException;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ApplicationListener;
import org.springframework.core.env.Profiles;
import org.springframework.web.util.UriComponentsBuilder;

public class LocalFrontendLauncher implements ApplicationListener<ApplicationReadyEvent> {
    private static final Logger log = LoggerFactory.getLogger(LocalFrontendLauncher.class);

    @Override
    public void onApplicationEvent(ApplicationReadyEvent event) {
        if (!(event.getApplicationContext() instanceof ServletWebServerApplicationContext context)
                || context.getWebServer() == null
                || context.getEnvironment().acceptsProfiles(Profiles.of("verify", "export-corpus"))) {
            return;
        }

        String url = UriComponentsBuilder.newInstance()
                .scheme("http")
                .host("localhost")
                .port(context.getWebServer().getPort())
                .path(context.getServletContext().getContextPath())
                .path("/")
                .build()
                .encode()
                .toUriString();
        log.info("学习界面已就绪：{}", url);

        boolean enabled = context.getEnvironment()
                .getProperty("docuagent.frontend.open-browser", Boolean.class, true);
        if (!enabled || !System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")) {
            return;
        }

        try {
            new ProcessBuilder("rundll32.exe", "url.dll,FileProtocolHandler", url).start();
        } catch (IOException | SecurityException exception) {
            log.warn("无法自动打开浏览器，请访问 {}：{}", url, exception.getMessage());
        }
    }
}
