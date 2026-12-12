# Message Hub Agent

用于多台 Android 双卡测试机的独立诊断客户端。服务端由 sms-hub 项目维护。

当前版本为工程骨架，启动页显示设备型号、Android 版本和 API 级别。应用暂未申请短信、通知或网络权限。

## 构建

使用 JDK 21、Android SDK Platform 36 和 Build Tools 36.0.0。设置 ANDROID_HOME 或在本机 local.properties 中指定 sdk.dir。

```sh
./gradlew :app:assembleDebug
```

调试包输出到 `app/build/outputs/apk/debug/app-debug.apk`。

## 开发路线

1. **v0.1 本地诊断**。用实机核对双卡 SMS 的 SubId、卡槽和号码，比较普通 SMS 与垃圾箱短信的可见字段。检查 Google Messages 无图预览通知、WhatsApp 同一应用内两个账号的通知和可读取附件。
2. **v0.2 企业归档验证**。在一台完全托管的测试机上，分别验证个人 RCS 图片和第三方商业卡片、按钮、接收订阅及垃圾箱分类。采集独立于发送平台。
3. **v0.5 服务端对接**。根据实测字段接入设备注册、消息和附件上传、离线补传及心跳。
4. **v1.0 批量部署**。先以 3～5 台不同机型验证重启、换卡、断网恢复和账号切换，再扩大部署。

归属缺少依据时保留未知。通知缺失不能证明进入垃圾箱，Google Messages 包名也不能确认消息协议。真实诊断样本请保存在本地忽略目录 `diagnostics/`。
