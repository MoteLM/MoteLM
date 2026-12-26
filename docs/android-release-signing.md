# Android Worker 正式发布签名规范

> 适用于 `apps/android/` 的正式发布 APK。调试构建默认使用 debug 签名，不能用于对外发布。

## 1. 为什么必须固定正式签名

Android 只允许同包名应用使用**同一签名证书**进行覆盖升级。签名不一致时只能卸载旧版再安装，后果包括：

- 配对凭据、偏好设置、任务队列被清除，需要重新扫码配对；
- 已通过新流程存入公共目录 `/sdcard/Bicycle/models` 的模型文件可以保留，但旧版本遗留在私有目录的数据会丢失；
- 同步任务历史与引擎设置会回到初始状态。

因此正式发布必须长期保存同一份发布 keystore，并确保每次发版使用同一 alias/密码。

## 2. 生成与保管 keystore

```powershell
keytool -genkeypair `
  -keystore apps/android/keystore/bicycle-release.jks `
  -alias bicycle `
  -keyalg RSA -keysize 4096 -validity 10000
```

- `apps/android/keystore/` 与 `apps/android/keystore.properties` 已在 `.gitignore` / `AGENTS.md` 中禁止提交。
- 请将 keystore、密码与 alias 存入团队密码管理器并做好离线备份；丢失私钥将无法再覆盖升级已发布版本。
- 不要为了省事复用 debug keystore 作为正式发布签名。

## 3. 本地配置 keystore.properties

文件位置：`apps/android/keystore.properties`（路径相对 `apps/android/`）：

```properties
storeFile=keystore/bicycle-release.jks
storePassword=你的store密码
keyAlias=bicycle
keyPassword=你的key密码
```

GitHub 发布工作流使用以下 Secrets（由发布流程负责写入临时 `keystore.properties`，不要提交到仓库）：

- `ANDROID_KEYSTORE_BASE64`
- `ANDROID_KEYSTORE_PASSWORD`
- `ANDROID_KEY_ALIAS`
- `ANDROID_KEY_PASSWORD`

自动 CI 工作流调整必须先经确认，不要擅自修改 `.github/workflows/`。

## 4. 发版前校验与构建

```powershell
# 1. 校验签名配置完整（缺少 keystore.properties 会失败）
.\apps\android\gradlew.bat -p apps/android :app:verifyReleaseSigning

# 2. 强制要求正式签名后构建 release（缺少配置会直接失败）
.\apps\android\gradlew.bat -p apps/android :app:assembleRelease -PrequireReleaseSigning=true

# 3. 校验产物签名证书
& "$env:ANDROID_HOME\build-tools\36.0.0\apksigner.bat" verify --print-certs `
  apps/android/app/build/outputs/apk/release/Bicycle-Worker-*-release.apk
```

也可以通过环境变量 `BICYCLE_REQUIRE_RELEASE_SIGNING=1` 强制要求正式签名。

## 5. 版本号与发布检查清单

- 修改 `apps/android/app/build.gradle.kts` 中的 `versionName`，并**递增 `versionCode`**（覆盖安装必须满足新版本 versionCode 大于旧版本）。
- 确认包名、`applicationId` 仍为 `dev.bicycle.app`，未意外修改。
- 在至少一台已安装上一版真机/测试机上验证覆盖安装成功、配对保持、模型目录保留。
- 检查 `apksigner verify --print-certs` 输出证书与上次发布一致。
- 检查公共模型路径迁移、首次权限引导、通知权限与前台服务启动。
- 评估正式分发渠道：`MANAGE_EXTERNAL_STORAGE` 适合侧载/企业分发；如上架 Google Play，需要单独评估权限合规或替代存储方案。
- 保留上次发布 APK 和 ProGuard/构建日志（当前未开启 minify），便于回滚排查。
