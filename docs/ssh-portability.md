# 导入与备份 SSH 连接

打开「设置 → 服务器」，从右上角菜单选择操作。整个流程使用 Android 系统文件选择器，无需指定文件管理应用或授予全部文件访问权限。

<img src="images/ssh-migration.png" width="280" alt="服务器管理菜单">

## 从 OpenSSH 配置导入

1. 选择「导入 SSH config」，打开 UTF-8 编码的配置文件（最多 512 KiB）。
2. 勾选要保存的别名，核对目标地址、用户名和每级跳板机。配置缺少 `User` 时，在下一页补充默认用户名。
3. 选择「从文件夹关联私钥」并授权存放私钥的目录，或逐个选择私钥。加密私钥可填写口令。检查每个文件对应的别名，取消任何不需要的关联。
4. 点击「确认导入」。与已有连接同名且目标、用户、认证方式及跳板路径相同的条目会跳过。缺少密钥时可在服务器详情中补充。首次连接时核对主机指纹。

示例配置适合使用虚构数据检查两级连接。

```sshconfig
Host gateway
    HostName jump.example
    User member
    IdentityFile ~/.ssh/gateway-key

Host compute
    HostName compute.example
    Port 2222
    User analyst
    ProxyJump gateway
    IdentityFile ~/.ssh/compute-key
```

`IdentityFile` 是匹配文件名的提示。手机无法直接读取电脑的家目录或其他应用的私有文件。目录匹配仅处理所选连接和跳板机引用的 `~/.ssh/文件名`，只检查所选目录的直接子文件。重名、子目录、`.pub`、`config` 和 `known_hosts` 等条目不会自动关联。单个私钥文件上限为 64 KiB。展开后的密钥路径提示最长为 1,024 个字符，每次导入的密钥和口令合计不超过 8,388,608 个字符，同一密钥按目标和跳板的实际份数计算。确认后，GHub 将私钥副本加密保存在本应用中，不会持久保存目录授权。请避免把明文私钥留在公共下载目录。

导入器支持具名 `Host`、通配符默认值、`HostName`、`User`、`Port`、`ProxyJump` 和常用认证参数。只使用首个匹配的 `IdentityFile`。导入时不会读取 `Include`、执行 `Match exec`、转发代理或运行远端命令。不能直接转换的 `ProxyCommand` 路由、跳板循环和部分无效条目会跳过。复杂 OpenSSH 配置应在连接前逐项复核。

## 迁移到新设备

| 选择 | 文件内容 | 恢复方式 |
| --- | --- | --- |
| 导出 SSH 设置 | 兼容 [v1 JSON](https://github.com/iawnix/GHub/pull/22)，包括主机、跳板、认证方式、Codex 路径、Socket 与工作目录，最多 1 MiB | 需要时另行补充凭据 |
| 加密完整备份 | 以上设置及已有的密码、私钥、私钥口令，最多 8 MiB | 输入独立备份密码，恢复后用新设备的本地密钥重新加密 |

两种备份都不包含会话、草稿、主机信任记录和键盘交互回答。普通备份会暴露主机名、用户名及路径，应妥善保管。加密备份的密码长度为 10 至 512 个字符，建议使用独立的长密码并与文件分开保存。遗失后无法通过原设备的 Android Keystore 找回。

卸载前请确认备份已保存到应用私有目录以外的持久位置。重装后选择「恢复 SSH 备份」打开文件，核对来源后确认。恢复不会自动连接。连接前请检查远端可执行文件和 Socket 路径。

- 为避免导入异常路径或过长的跳板链，两种备份的导出和恢复均拒绝含控制字符的字段或超过 32 级的跳板路径。
- 默认合并遵循 v1 的数量规则。相同配置存在多条时仅补足差额，已有连接及凭据保持不变。
- 勾选覆盖只更新名称、目标、用户、认证方式和全部跳板匹配的离线连接。保持原连接 ID，优先匹配设置完全一致的项。缺失的密码或私钥不会清空现有凭据。匹配不唯一或目标仍连接时会中止整次恢复。
- 完整备份沿用 [原提案](https://github.com/iawnix/GHub/pull/24) 的 `GHUBSSH` v1 封装。采用 PBKDF2-HMAC-SHA256（600,000 次迭代、16 字节随机盐）与 AES-256-GCM（12 字节随机 nonce、128 位标签）。格式标识与版本作为 AAD。密码错误或文件认证失败时不会写入配置。

## 在模拟器复核

在空白测试模拟器上运行 `ConfigImportDeviceTest`。该测试通过 Android 活动结果接口核对通用目录选择 Intent，模拟取消和返回目录，使用进程内文档提供程序验证文件过滤与确认导入。测试文件为合成数据。

```sh
./gradlew :app:testDebugUnitTest --tests '*HostProfileBackupTest' --tests '*ServerBackupTest' --tests '*OpenSshConfigTest'
./gradlew -PpreviewApplicationId=dev.remotegpt.portabilitytest \
  -Pandroid.testInstrumentationRunnerArguments.class=dev.remotegpt.app.ConfigImportDeviceTest \
  :app:connectedDebugAndroidTest
```

另可在模拟器上手动导入上方示例，勾选 `compute`，点「从文件夹关联私钥」。检查系统目录选择器可打开和取消。选择空目录后应提示未匹配，仍能逐个选择文件。不要把真实凭据、主机或工作目录放进测试截图。
