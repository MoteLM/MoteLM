# Android Worker 真机冒烟清单

## 自动基础冒烟

```powershell
.\apps\android\scripts\smoke.ps1 -Serial <设备序列号>
```

脚本会安装/复用 debug APK（不存在时构建含 Rust `arm64-v8a` 的完整 APK）、启动 `MainActivity`、确认进入前台、检查崩溃日志并打印版本。若旧包签名不同，按提示先确认是否卸载旧版（公共模型目录保留，配对信息会清除）。

## 仪器化测试

```powershell
# 编译真机测试 APK 并运行 MainActivity 启动冒烟与 Keystore 加密回归
.\apps\android\gradlew.bat -p apps/android :app:connectedDebugAndroidTest -PskipRust=true
```

也可只运行单组：
```powershell
adb shell am instrument -w -e class dev.bicycle.app.pairing.PairingCryptoInstrumentedTest `
  dev.bicycle.app.test/androidx.test.runner.AndroidJUnitRunner
```

## 首次安装 / 权限

- [ ] 首次启动显示引导页，共享存储未授权时无法进入主界面。
- [ ] API 30+：「所有文件访问权限」授权返回后引导页状态变为已授权；API 26–29：弹出存储权限并通过。
- [ ] 通知权限（Android 13+）与电池优化白名单可从引导页开启。
- [ ] 点击完成进入主界面；杀进程重开不再重复显示引导页。
- [ ] 在系统设置撤销「所有文件访问权限」后返回 App：服务停止并回到重新授权页。
- [ ] 重新授权后自动进入主界面并恢复自动重连。

## 配对与连接

- [ ] 首页扫码配对成功，TLS 指纹写入，服务启动并上线。
- [ ] 断网/切 Wi-Fi 后自动重连或通过 mDNS/UDP 找回路由器。
- [ ] 清除配对后服务停止、凭据清理，模型文件保留。

## 模型存储与迁移

- [ ] 旧版本私有目录存在模型时，授权后迁移到 `/sdcard/Bicycle/models`（或所选 SD 卡），不重复下载。
- [ ] 迁移过程中杀掉 App，重开后重试不产生重复模型或损坏 `state.json`。
- [ ] 已选择 SD 卡后移除 SD 卡重开：提示存储卷不可用，可点「改用手机内置存储」恢复。
- [ ] 模型页、仓库页、存储页显示的模型状态与 `state.json` 一致。

## 模型下载与同步

- [ ] 撤销存储权限后点击下载：先跳转/弹窗申请授权；授权成功后自动入队并开始下载；拒绝后不下载。
- [ ] 多 GB 模型下载中暂停/继续，`.part` 断点续传生效，完成后 SHA-256 校验通过。
- [ ] PC 尚无模型时显示等待 PC 下载进度，完成后自动同步到手机。
- [ ] 连续排多个同步任务，同一时间只跑一个，失败/暂停/重试/移除记录正常。
- [ ] 强杀 App/重启手机后未完成任务队列保留并从断点继续。

## 推理服务与模型切换

- [ ] 启动/重启/切换模型前若缺少通知权限会申请；拒绝通知仍可启动服务。
- [ ] 默认模型预加载、手动切换模型后路由端上报的 active model 一致。
- [ ] CPU 校准完成并应用到后续加载。
- [ ] 生成过程中停止/取消不会卡死，`:llm` 进程被杀后自动恢复。
- [ ] 删除正在使用/同步中的模型被拒绝；删除模型后默认预载配置更新。

## 构建与日志

- [ ] `./apps/android/gradlew -p apps/android :app:testDebugUnitTest`
- [ ] `./apps/android/gradlew -p apps/android :app:assembleDebug`（完整 Rust arm64 构建）
- [ ] 日志页与 logcat（tag `BicycleRust`）无异常崩溃。
