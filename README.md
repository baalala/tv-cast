# 电视推送（tvcast）

包名 `com.mingyue.tvcast`，v2.8。往家里那台老电视推视频：贴一条视频链接、抖音直播间分享，或者选手机里的本地视频，让它在上头播。纯原生、零第三方库，只用 `MediaExtractor` / `MediaCodec` / `OpenGL ES` / 裸 socket。

电视是 DLNA renderer 但很挑：编码不对就「设置被拒」，分辨率超了直接断连，所以思路是**在手机上先把它喂得下，再推**——能直连播的就直连，不能的转一道。

## 关键路径

- `Dlna.java` —— 裸 socket 发 SSDP `ssdp:discover` 找电视，解析 `friendlyName` / 控制地址，再发 UPnP `SetAVTransportURI` + `Play`。不依赖任何 DLNA 库。
- `LocalServer.java` —— 手机上起个小 HTTP 服务，把本地文件或转好的直播流按 DLNA 头（`contentFeatures.dlna.org` 那些）流式吐给电视，短 token 做路径。
- `MediaProbe.java` / `Probe.java` —— 只读文件头（或从网上取一小段）判断电视能不能直接吃：编码、分辨率、时长。
- `DouyinLive.java` —— 抖音直播间分享链接 → 最高画质那一档的 FLV 地址。
- `FlvTs.java` / `TsMuxer.java` —— FLV 重封装成 MPEG-TS，只搬数据不解码；TS 封装器吃 H.264 AnnexB + AAC 裸帧。
- `Transcoder.java` + `GlPipeline.java` —— 实在播不了的才走硬解 → OpenGL 缩放 → 硬编 H.264/AAC → TS。老电视最高只吃 1920×1080，超了会断连，所以缩放目标定在 1080p。
- `CastService.java` —— 常驻通知栏，切后台、锁屏都保住中转。
- `CastLog.java` —— 日志写在应用缓存里，设置页能导出到手机 Download，出问题翻它。

## 编译

```sh
export TVC_TC=/workspace/源码/toolchain      # android-13.jar / d8.jar / keystore.jks
export TVC_KS_PASS=你的keystore口令           # 或写进 $TVC_TC/keystore.pass
bash build.sh                                # 产物 $TVC_OUT，默认 成品/电视推送.apk
```

minSdk 23，targetSdk 33。手机和电视得在同一个网络里（作者自己是手机开热点、电视连热点）。

## 已知

- 只推视频/直播，不做整屏镜像（试过，那台电视走不通，已放弃）。
- 彩信、DRM 内容不在考虑范围内。
- 转码链路受硬编解码器和电视固件限制，某些源仍然只能提示「得转码」；日志导出后好定位。
- 抖音直播的取流接口经常改，`DouyinLive` 里的地址规则可能过期。

## 说明

仅供个人在自家局域网内使用，不涉及任何外部服务。
