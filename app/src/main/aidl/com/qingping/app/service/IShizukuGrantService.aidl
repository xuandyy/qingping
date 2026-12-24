package com.qingping.app.service;

interface IShizukuGrantService {
    void destroy() = 16777114;
    int grantWriteSecureSettings(String packageName) = 1;
}
