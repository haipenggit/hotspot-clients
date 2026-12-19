# 热点设备IP (Hotspot Clients)

在开热点的安卓手机上，查看连接设备的内网IP。

## 为什么普通扫描App查不到

普通局域网扫描App扫的是手机当前连接的WiFi/移动网络网段。
开热点时，连接设备在另一张虚拟网卡（`ap0`/`swlan0`等）后面，
所以在热点主机上扫不到它们。

## 这个App怎么做

1. 枚举本机所有网卡，找出热点（SoftAP）网卡的网段
2. 对该网段 `/24` 做 ICMP + TCP 端口探测
3. 列出所有在线IP，标注本机网关

免root、无广告、无追踪。注意：Android不允许普通App读取
其他设备的MAC地址，所以列表只有IP；用排除法即可定位目标设备
（如ESP32：排除网关、自己的手机/平板，剩下的就是它）。

## 构建

推送到GitHub后，Actions会自动构建APK，在
`Actions → Build APK → Artifacts` 下载 `app-debug.apk`。

本地构建需要 JDK 17 + Android SDK 34：

```
gradle assembleDebug
```

## 许可证

MIT
