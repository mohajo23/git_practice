package com.soundroute.app;

interface IRouterService {
    // Reserved transaction code Shizuku uses to tear down the user service.
    void destroy() = 16777114;

    // Replace all routing rules (JSON array). Returns a human-readable status.
    String applyRules(String json) = 1;

    String status() = 2;

    String diagnostics() = 3;

    String setBtOffloadDisabled(boolean disabled) = 4;
}
