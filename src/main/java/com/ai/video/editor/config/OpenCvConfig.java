package com.ai.video.editor.config;

import nu.pattern.OpenCV;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class OpenCvConfig {
    static {
        OpenCV.loadLocally();
    }
}
