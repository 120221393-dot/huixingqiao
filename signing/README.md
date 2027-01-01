# 发布签名（加密态）

Android 发布证书 `vgateway.jks` 以**加密文件**形式保存在此目录，用于让没有原始 keystore 的环境也能构建可覆盖安装的 Release APK。

| 文件 | 说明 |
| --- | --- |
| `vgateway.jks.enc` | 加密后的发布 keystore（2,736 字节） |
| `unlock-signing.sh` | 解密脚本：输入口令 → 还原 `vgateway.jks` → 校验 SHA-256 |
| `README.md` | 本说明 |

> 仓库是公开的，所以这里**只有密文**。解密口令与 keystore 自身口令**不在仓库内**，请向维护者索取。
> 不要把还原出的 `*.jks` 或任何口令提交回仓库（`.gitignore` 已忽略 `*.jks`、`*.keystore`）。

## 加密参数

- 算法：AES-256-CBC（`openssl enc`，`Salted__` 头，随机 salt）
- 密钥派生：PBKDF2-HMAC-SHA256，600000 次迭代
- 明文校验：还原后 `vgateway.jks` 的 SHA-256 应为
  `298ce4b8b16524264148d7b7f8d8c17fdaf4cd1f06655f4f7514ddc59c839ea8`
- 证书指纹 SHA-256：`9D:AE:7D:32:83:11:CA:A3:54:90:36:4E:E1:CD:5F:7C:F0:82:56:53:49:8F:3D:86:E0:E1:30:04:1D:0D:02:CF`（CN=Vertex Gateway，别名 `vgateway`）

## 一、解密并设置签名环境

需要向维护者索取两项：**加密口令**（解开 `vgateway.jks.enc`）与 **keystore 口令**（`vgateway.jks` 自身的库口令/密钥口令，两者相同）。

在 Git Bash / macOS / Linux 中（推荐，需要 `openssl` 3.x 与 `sha256sum`）：

```bash
bash signing/unlock-signing.sh            # 还原到 signing/vgateway.jks，并校验 SHA-256
# 或指定输出位置： bash signing/unlock-signing.sh /path/to/vgateway.jks

export ANDROID_KEYSTORE_PATH="$(pwd)/signing/vgateway.jks"
export ANDROID_KEY_ALIAS=vgateway
export ANDROID_KEYSTORE_PASSWORD='<keystore 口令>'
export ANDROID_KEY_PASSWORD='<keystore 口令>'

cd Android && ./gradlew --offline :app:assembleRelease
```

也可以手动执行等价的 openssl 命令（口令用交互方式输入，不要写在命令行参数里）：

```bash
openssl enc -d -aes-256-cbc -pbkdf2 -iter 600000 -md sha256 \
  -in signing/vgateway.jks.enc -out signing/vgateway.jks
sha256sum signing/vgateway.jks   # 应为 298ce4b8...9ea8
```

Windows（无 Git Bash 时）可用安装了 `openssl` 的终端执行同一命令；`gradlew.bat --offline :app:assembleRelease` 同理，构建前在 cmd 中 `set` 上述 4 个变量。

产物：`Android/app/build/outputs/apk/release/app-release.apk`

## 二、验证签名

```bash
<JDK17>/bin/keytool -list -v -keystore signing/vgateway.jks -storepass '<keystore 口令>'
# 或验证 APK：
<SDK build-tools>/apksigner verify --print-certs Android/app/build/outputs/apk/release/app-release.apk
```

指纹应等于上面的 `9D:AE:7D:32:...:1D:0D:02:CF`。

## 三、安全注意事项

1. 解密口令与 keystore 口令只通过私下渠道传递，不要写进 issue、commit、PR、CI 日志或公开聊天。
2. 还原出的 `signing/vgateway.jks` 用完建议删除；`git status` 确认它不会出现在提交里（`.gitignore` 已忽略 `*.jks`）。
3. 若怀疑口令或密文泄露：立即换新口令重新加密本文件并更新本说明中的校验值；若怀疑 keystore 本身泄露，则需作废旧证书并评估重新签发策略（换证书后旧安装无法直接覆盖升级）。
4. 证书有效期至 2054-05-07，期间无需续期。
