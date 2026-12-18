# App 更新与 APK 下载链路测试报告

清单补齐后的最新结果见[更新流程复测报告](2026-12-18-app-update-flow-retest-report.md)。本文保留首次测试记录。

测试时间：2026-12-18 12:22:55 至 12:27:50（北京时间）。测试源码：`1c54ed4d6ac13803d71533acf391c2b5db7daa1e`。

**结论：主备服务的更新检查和 APK 下载正常；GitHub 自动兜底更新当前未打通。** GitHub 直连和 `gh-proxy.org` 可以完整下载 APK，但缺少客户端所需的 `update.json`；`ghfast.top` 在本次测试网络下持续发生 TLS 握手失败。

本次测试后，按用户要求已从当前客户端配置移除 `ghfast.top`。当前默认顺序为自有主服务、备用服务、GitHub 直连、`gh-proxy.org`；以下保留测试时的线路结果。

## 测试范围与方法

从当前工作机发起 40 次公开 HTTP GET 请求，覆盖主备服务健康检查、标准版和 Android 5 兼容版的版本检查、实际 APK 地址、GitHub 直连和两个加速域名。更新检查采用 App 的请求参数和时限：自有服务最多 6 秒，GitHub 更新清单最多 15 秒，健康检查最多 3 秒。文件下载允许跟随跳转，保持 HTTPS 证书校验，单文件最多等待 120 秒；App 下载总时限为 10 分钟。

共尝试 10 次完整 APK 下载，8 次成功、2 次因 `ghfast.top` TLS 握手失败而未开始下载。对成功下载的文件核对完整字节数、SHA-256、ZIP CRC、包名、版本代码、版本名、最低 SDK 和 APK 签名块中的证书摘要。测试未向第三方来源发送设备 ID、账号或 Cookie。

实测覆盖服务接口和文件下载；自动故障切换的结论还结合当前客户端源码核对。Android 真机或模拟器中的路由切换、状态持久化、后台恢复、权限授权和实际覆盖安装尚未实测；签名证书摘要一致也不替代 Android 系统的 APK 签名算法验证。

[结构化测试证据](test-results/2026-12-18-app-update-flow.json)记录请求地址、HTTP 状态、耗时、跳转、服务响应和 APK 核对结果。下载样本与临时检查程序保存在本地 `outputs/update-flow-20261218/`。

## 线路结果

| 线路 | 更新检查 / 更新清单 | 标准版 APK | Android 5 APK | 判断 |
| --- | --- | --- | --- | --- |
| 主服务 `hg.678120.cn:8888` | HTTP 200，版本 `1.4.28` | HTTP 200，完整校验通过，15.60 秒 | HTTP 200，完整校验通过，38.66 秒 | 服务接口与下载通过 |
| 备用服务 `123.57.172.104` | HTTP 200，版本 `1.4.28` | HTTP 200，完整校验通过，14.04 秒 | HTTP 200，完整校验通过，28.43 秒 | 服务接口与下载通过 |
| GitHub 直连 | `update.json` HTTP 404 | HTTP 200，完整校验通过，3.48 秒 | HTTP 200，完整校验通过，2.01 秒 | 文件下载通过，自动更新未通过 |
| `ghfast.top` 加速 | TLS 握手失败 | TLS 握手失败 | TLS 握手失败 | 未通过 |
| `gh-proxy.org` 加速 | `update.json` HTTP 404 | HTTP 200，完整校验通过，1.61 秒 | HTTP 200，完整校验通过，1.80 秒 | 文件下载通过，自动更新未通过 |

下载耗时来自同一轮并发采样，仅用于说明这次请求完成情况，不作为线路速度排名。

## 主备服务更新检查

主入口：`https://hg.678120.cn:8888`。备用入口：`http://123.57.172.104`。

两条线路的 `/healthz` 均返回 HTTP 200，内容满足客户端恢复条件：`service=hongguoTvServer`、`status=ok`。响应耗时分别为 0.22 秒、0.10 秒。主入口 TLS 证书正常通过当前工作机信任链校验。

更新检查使用以下参数，不传 `install_id`：

```text
/api/v1/update?versionCode=1427&platform=android&source=manual&version_name=1.4.27&sdk_int=26&variant=standard
/api/v1/update?versionCode=1427&platform=android&source=manual&version_name=1.4.27&sdk_int=21&variant=android5
```

同时检查已安装版本 `1428` 和更高版本 `1432`，共覆盖 14 个主备更新请求，全部 HTTP 200、JSON 可解析。结果如下：

| 线路 | 渠道 | 旧版本 `1427` | 同版本 `1428` | 更高版本 `1432` |
| --- | --- | --- | --- | --- |
| 主服务 | `standard` | `available=true`，0.74 秒 | `available=false`，0.56 秒 | `available=false`，0.72 秒 |
| 主服务 | `android5` | `available=true`，0.73 秒 | `available=false`，0.56 秒 | `available=false`，0.72 秒 |
| 备用服务 | `standard` | `available=true`，0.36 秒 | `available=false`，0.53 秒 | `available=false`，0.36 秒 |
| 备用服务 | `android5` | `available=true`，0.36 秒 | `available=false`，0.42 秒 | `available=false`，0.36 秒 |

自有服务当前发布版本为 `1.4.28 / 1428`，任务号为 `428`。旧版本正确发现更新；同版本不重复更新；更高版本不被降级。`standard` 返回最低 SDK 24，`android5` 返回最低 SDK 21，两种包有各自独立的下载地址、大小和 SHA-256。兼容版在 SDK 36 上请求 `variant=android5` 时，两条服务仍返回兼容版，符合兼容包继续沿用原渠道的规则。

主备响应中除请求时间等字段外，目标版本、渠道、文件大小、SHA-256、任务号、源码提交和签名证书摘要一致。

## APK 地址和文件核对

| 来源 | 渠道 | 实测完整地址 | HTTP 结果 |
| --- | --- | --- | --- |
| 主服务 | `standard` | `https://hg.678120.cn:8888/api/v1/releases/1428/apk?variant=standard&task_id=428` | HTTP 200 |
| 主服务 | `android5` | `https://hg.678120.cn:8888/api/v1/releases/1428/apk?variant=android5&task_id=428` | HTTP 200 |
| 备用入口实际下载地址 | `standard` | `http://123.57.172.104/api/v1/releases/1428/apk?variant=standard&task_id=428` | HTTP 200 |
| 备用入口实际下载地址 | `android5` | `http://123.57.172.104/api/v1/releases/1428/apk?variant=android5&task_id=428` | HTTP 200 |
| GitHub 直连 | `standard` | `https://github.com/superhuluwa/hongguoTV/releases/download/build-v1.4.32-1432/hongguotv-kotlin-1.4.32.apk` | HTTP 200 |
| GitHub 直连 | `android5` | `https://github.com/superhuluwa/hongguoTV/releases/download/build-v1.4.32-1432/hongguotv-kotlin-1.4.32-android5.apk` | HTTP 200 |
| ghfast.top | `standard` | `https://ghfast.top/https://github.com/superhuluwa/hongguoTV/releases/download/build-v1.4.32-1432/hongguotv-kotlin-1.4.32.apk` | TLS 握手失败 |
| ghfast.top | `android5` | `https://ghfast.top/https://github.com/superhuluwa/hongguoTV/releases/download/build-v1.4.32-1432/hongguotv-kotlin-1.4.32-android5.apk` | TLS 握手失败 |
| gh-proxy.org | `standard` | `https://gh-proxy.org/https://github.com/superhuluwa/hongguoTV/releases/download/build-v1.4.32-1432/hongguotv-kotlin-1.4.32.apk` | HTTP 200 |
| gh-proxy.org | `android5` | `https://gh-proxy.org/https://github.com/superhuluwa/hongguoTV/releases/download/build-v1.4.32-1432/hongguotv-kotlin-1.4.32-android5.apk` | HTTP 200 |

备用接口返回的原始 `apk_url` 仍然指向 `https://hg.678120.cn:8888`。当前客户端 `AppUpdateConnection.ownDownload()` 会通过 `AppServiceEndpoints.urlAt()` 将本服务 APK 链接改写为所选线路，并保留 `/api/v1/releases/1428/apk`、`variant` 和 `task_id=428`。上表备用行实际访问的是改写后的 HTTP IP 地址，两种 APK 都直接返回 200，没有跳回主服务，文件与主入口完全一致。因此当前代码具备备用下载所需的地址转换；直接复制备用接口的原始 `apk_url` 仍会访问主服务。

GitHub 直连的两种 APK 均经过一次 302，跳转到 `release-assets.githubusercontent.com` 后返回 200；跳转域名属于客户端允许名单。`gh-proxy.org` 两种 APK 均直接返回 200，没有跳转。成功响应均为 `application/vnd.android.package-archive`，声明长度与实际下载长度一致。

| 版本 | 渠道 | 最低 SDK | 字节数 | 实际 SHA-256 |
| --- | --- | --- | --- | --- |
| `1.4.28` / `1428` | `standard` | 24 | 1,528,329 | `ff733bf21d3121f74e9594d3608a04ed836d8943d9bde66d4e1f9ad4d399c4a8` |
| `1.4.28` / `1428` | `android5` | 21 | 4,188,646 | `45ea3a55ddb9fb5a958bfceae4a8d5b662049d830f2f52560ed774f70b29be12` |
| `1.4.32` / `1432` | `standard` | 24 | 1,537,237 | `637fea2cb26458f58f1c8e0c8bd395db798e2d7438d766a9b08ba86a3014537a` |
| `1.4.32` / `1432` | `android5` | 21 | 4,198,527 | `2f60a4c5d4f43e4faba7373b281b848f73e00a6505a56501416b5c955997588c` |

8 个成功下载样本的包名均为 `com.huluwa.nativeapp`，ZIP CRC 正常，Manifest 中的版本、最低 SDK 与预期一致。主备 APK 的大小和 SHA-256 与更新接口一致；GitHub 与 `gh-proxy.org` APK 的大小和 SHA-256 与 GitHub Release API 的附件信息一致，两个来源下载出的同渠道文件完全一致。

四种独立构建均包含 APK v2 签名块，证书 SHA-256 一致：

```text
6a96d222058b56059e45fc0507c347459aa6559e42b3e4f7601f2504be1f66a3
```

这证明本次样本的发布签名身份相同；实际能否覆盖设备上已安装的版本，还取决于设备现有安装包证书及 Android 系统安装检查。

## GitHub 与加速域名的更新清单

客户端通过公开 Release 附件读取 `update.json`，不会根据 APK 文件名或 Release API 自行合成清单。因此“APK 可以下载”仍不足以使自动更新成立。

| 来源 | 实测清单地址 | 结果 |
| --- | --- | --- |
| GitHub 直连 | `https://github.com/superhuluwa/hongguoTV/releases/latest/download/update.json` | HTTP 404 |
| GitHub 直连 | `https://github.com/superhuluwa/hongguoTV/releases/download/build-v1.4.32-1432/update.json` | HTTP 404 |
| GitHub 直连 | `https://github.com/superhuluwa/hongguoTV/releases/download/build-v1.4.28-1428/update.json` | HTTP 404 |
| ghfast.top | `https://ghfast.top/https://github.com/superhuluwa/hongguoTV/releases/latest/download/update.json` | TLS 握手失败 |
| ghfast.top | `https://ghfast.top/https://github.com/superhuluwa/hongguoTV/releases/download/build-v1.4.32-1432/update.json` | TLS 握手失败 |
| ghfast.top | `https://ghfast.top/https://github.com/superhuluwa/hongguoTV/releases/download/build-v1.4.28-1428/update.json` | TLS 握手失败 |
| gh-proxy.org | `https://gh-proxy.org/https://github.com/superhuluwa/hongguoTV/releases/latest/download/update.json` | HTTP 404 |
| gh-proxy.org | `https://gh-proxy.org/https://github.com/superhuluwa/hongguoTV/releases/download/build-v1.4.32-1432/update.json` | HTTP 404 |
| gh-proxy.org | `https://gh-proxy.org/https://github.com/superhuluwa/hongguoTV/releases/download/build-v1.4.28-1428/update.json` | HTTP 404 |

GitHub 最新公开发布是 `build-v1.4.32-1432`，源码提交为 `8a33db2a8f53b112be58bbb874cda7862c2715ab`，发布时间为 2026-12-17 18:45:17（北京时间）。该 Release 的 Assets 只有标准版和 Android 5 版 APK，没有 `update.json`。`build-v1.4.28-1428` 的 Assets 也只有两种 APK，没有清单。

`ghfast.top` 的首次清单、重复清单、两个固定版本清单、两种 APK、域名首页，以及额外指定 TLS 1.2 / HTTP 1.1 的请求全部在握手阶段失败，没有收到 HTTP 响应。错误原文：

```text
curl: (35) OpenSSL SSL_connect: SSL_ERROR_SYSCALL in connection to ghfast.top:443
```

该结果说明当前工作机网络无法完成与该域名的 TLS 握手，尚不能据此认定所有用户网络都不可用。

## 故障切换对当前流程的影响

以下判断结合单线路实测和当前客户端源码，未对线上服务执行停服或故障注入，也未在 Android 进程中运行切换。

| 场景 | 当前代码行为与实测依据 | 判断 |
| --- | --- | --- |
| 主服务正常 | 更新接口可返回目标版本，两种 APK 完整下载并通过文件身份核对 | 服务链路通过 |
| 主服务检查失败，备用可用 | 源码下一来源为备用；备用更新接口独立返回有效响应 | 单线路通过，自动切换尚未在 Android 上实测 |
| 主 APK 下载失败，备用可用 | 当前代码会改写到备用地址；备用地址完整下载，大小和 SHA-256 与主入口相同 | 备用下载路径通过，自动切换尚未在 Android 上实测 |
| 主备更新检查都失败 | 后续依次读取 GitHub、`ghfast.top`、`gh-proxy.org` 清单；本次均为 404 或 TLS 失败 | GitHub 自动兜底当前不能完成 |
| 主备 APK 下载都失败 | 跨来源下载先取目标版本 `1428` 的清单；固定标签清单也不存在 | GitHub 下载兜底当前不能完成 |
| GitHub 直连失败后尝试加速 | `ghfast.top` TLS 失败；`gh-proxy.org` APK 可下载，但清单仍缺失 | 加速下载可用，自动更新链路未打通 |
| 自有服务返回“没有更新” | 客户端视为正常业务结果并结束检查，不再继续查询 GitHub | 当前 `1428` 及更高版本不会仅因 GitHub 有 `1432` 就收到更新 |

GitHub 上 `1428` 两种 APK 的附件 SHA-256 与本次主备下载一致；跨来源同产物条件具备文件依据，当前阻塞点仍是缺少固定标签的 `update.json`，并非 APK 缺失。

## 待处理事项

1. 在需要用于 GitHub 自动更新的正式 Release 中提供与实际 APK 对应的 `update.json`，同时保证 `latest` 和客户端可能继续下载的固定版本标签都有清单。最新发布和跨来源固定标签清单都需要分别复测。
2. 核对自有服务仍发布 `1428` 是否为预期。若希望用户更新到 GitHub 的 `1432` 或后续版本，需要通过既有发布流程使自有服务与目标版本对齐；当前行为会正常结束于自有服务的“没有更新”。
3. 已按用户要求移除 `ghfast.top`，GitHub 应急线路保留直连和 `gh-proxy.org`。
4. 提供包含 GitHub 兜底代码和新主域名配置的新版客户端。目前公开的 `1.4.32` 早于这两项源码改动。新版就绪后，在 Android 5 和标准版设备上补做故障切换、恢复、授权与覆盖安装验证。
