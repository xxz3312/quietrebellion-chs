# Quiet Rebellion 中文版

基于 MadEyez/quietrebellion 的 Android 实现（MIT），主要面向 Bose QuietComfort Ultra Headphones 二代（wolverine，PID 0x4082）。保留上游蓝牙 BMAP/RFCOMM 协议代码和原有全部控制功能。

## 0.11

- 修复服务目录地址兼容：支持官方目录返回的根地址、相对路径及 Bose 自有 HTTPS 域名；手动覆盖仍限 Bose API 域名。拒绝第三方域名、明文 HTTP、重定向、带凭证或不安全路径的服务 URL。
- OTA 查询显示输入校验、目录请求/解析、服务 URL 校验、更新请求及元数据解析等阶段。只有真实收到 HTTP 401/403 时提示可能需要授权；其他错误显示固定诊断代码，不记录密钥、GUID 或签名下载链接。
- 添加目录和更新响应单元测试。仍未实机验证服务器响应和固件安装。

## 0.10

- 官方 APK 13.4.2 的 `audio_mode_*` 简体中文资源确认预设名称：安静、感知外界、沉浸式音效、电影。区分 BMAP 模式槽位和语音提示编号；屏蔽未配置的可编辑槽位，对乱码名称按已知提示编号回退。自定义有效 UTF-8 名称保持原样；未知编号显示“模式 N”，不猜测名称。
- 固件管理新增实验性 OTA 查询。静态分析确认 `svc-naota-update-service` 动态服务地址后追加 `/update`，GET 查询字段为 `productID`（GUID，不是 0x4082）、`productType`（wolverine）、`firmwareVersion`、`fields`（deferrable,metadata,updateAvailable,baseUrl,versionInfo）、`signatureType`（设备编码）。响应的 `versionInfo` 和 `baseUrl` 是字符串；`metadata.CRC` 为十六进制 CRC32 字符串，`metadata.length` 为数值。
- 官方 APK 还确认产品服务目录 GET `https://services.api.bose.io/discovery/discover/product/{guid}`，响应 `services[svc-naota-update-service].url` 为 OTA 动态基础地址。新增自动发现，保留手动覆盖。尚未获得真实服务目录响应、服务授权或本型号实际 OTA 响应。因此查询界面需要必要时输入授权 API key；服务基础地址默认自动发现。通过只读 BMAP [18.12] 确认机型、[0.12] 获取 16 字节 GUID、[18.11] 获取 OTP 类型（2=development、3=production），自动填充设备参数；未能读取时可手动填写。尚待实机验证。不会保存这些值或内置官方 App 凭证。
- 服务响应通过 HTTPS 获取，下载限 Bose OTA CDN，并检查官方元数据中的文件长度及 CRC32。保留 SHA-256 手动下载路径。CRC32 仅是完整性检查，尚未验证签名、机型兼容性及耳机刷写协议，不能安装。所有联网均需主动点击。

## 0.9

- 恢复桌面及工具栏应用名为 Quiet Rebellion，中文界面不变；保留原 CHS 包名，避免丢失本地设置。
- Material 3 主题，支持的 Android 12+ 设备使用动态配色；其他设备使用标准 M3 回退色。外观菜单可跟随系统、浅色或深色。
- 系统栏透明，内容避开状态栏、挖孔与导航栏，图标明暗随主题变化。
- 选择设备后立即记住蓝牙地址；再次打开自动连接上次设备，未配对时重新选择。通过右上角菜单“选择设备”手动切换。

## 0.8-chs

- 跟随系统简体中文语言，翻译界面、通知和内置聆听模式；用户自定义模式名称原样显示。
- 独立包名 `net.quietrebellion.chs`，不覆盖上游版本。同一时间只运行一个耳机控制应用。
- 菜单中的固件管理显示当前连接设备固件版本（通过原有 BMAP GET）。
- 手动输入 Bose OTA CDN 上已经确认的固件资源 HTTPS 地址及可信来源的 SHA-256，可下载到应用私有缓存。该流程仅在点击下载时联网，禁用明文 HTTP、跨域和重定向；校验不匹配、取消或中断均清理临时文件。
- SHA-256 是完整性校验，不等同于 Bose 固件签名校验或机型兼容性确认。没有自动查询最新版本、没有蓝牙刷写、没有安装功能。官方更新入口链接用于在支持的电脑上继续操作。
- 通过 Actions 构建 debug APK 并运行单元测试，不需签名密钥；正式发布仍使用上游的 release 签名工作流。

## 实机验证

1. 停止官方 Bose 应用和上游 Quiet Rebellion，系统设置先配对耳机。
2. 安装 CI 下载的 debug APK，授予附近设备权限（通知权限可选）。
3. 关闭 Wi-Fi 和移动网络，检查连接、降噪、EQ、空间音频、多点连接及重连。
4. 在固件管理中确认当前版本与官方 App 一致。
5. 仅对已知官方文件进行下载校验测试；不进行刷写。
6. Android 17 和特定耳机固件需实机测试，暂不保证兼容。

## OTA 后续研究

上游 NOTES.md 记录 FirmwareUpdate block (3) 的只读功能和 USB 更新通道，但未提供可验证的 Android OTA 清单请求结构、固件签名规则或可靠的安装/恢复序列。下一步应使用实际 QC Ultra 二代及合法取得的官方 App 更新请求/响应、无凭证的 OTA 下载元数据和蓝牙/USB 更新日志确认协议。不要提交账号、token、序列号、MAC 地址或带签名参数的私人下载 URL。确认机型、签名、电量、传输重试和恢复策略后才能实现刷写。

### Bose 13.4.2 APK 静态分析（尚未实机验证）

在用户提供的 APK 中确认了免账户登录更新组件 `OtgNoAuthOtaFirmwareUpdateApi` 和 `OtgNoAuthOtaFirmwareDownloadHelper`。该 API 使用动态服务地址（服务目录标识 `svc-naota-update-service`），查询字段包括 `productID`、`productType`、`firmwareVersion`、`fields`、`signatureType`，响应模型包含 `updateAvailable`、`baseUrl`、`versionInfo`、`deferrable` 和 `metadata`（其中包括 CRC、文件长度、预估安装时长）。客户端仍构造 API 请求头（包括 x-api-key），所以“免账户登录”不代表完全无 API 授权。尚未验证实际服务地址、字段取值、授权方式或响应；未复制官方 App 的密钥或认证材料。CRC 也不能替代固件签名验证。

官方实现中的 BMAP 更新组件包含同步、初始化、数据传输（含序号及 CRC）、验证、执行、重置等步骤。静态类名不是对 wolverine 固件的实际传输顺序或操作码验证。请先收集实机更新过程中的去敏元数据和 BMAP 事件，才能完成自动查询及安全安装。
