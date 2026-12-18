# App 更新与 APK 下载流程复测报告

测试时间：2026-12-18 12:35:53 至 12:37:22（北京时间）。测试源码：`18e22157c1cde14a84b09f0e9b1c1c2ace6eb0e2`。

**结论：主服务、备用服务、GitHub 直连和 `gh-proxy.org` 的当前版本检查及 APK 下载均通过接口级实测。`1.4.32` 的更新清单已补齐，GitHub 新版检查与下载的依赖已具备；自有服务当前目标 `1.4.28` 的固定标签清单仍缺失，因此该版本在主备下载均失败后的跨来源下载仍受阻。**

本次仅测试当前保留的四条线路，顺序为主服务 → 备用服务 → GitHub 直连 → `gh-proxy.org`。

## 测试范围和证据

共发起 32 次公开 HTTP GET 请求：2 次健康检查、14 次主备更新检查、6 次 GitHub/加速更新清单读取、8 次完整 APK 下载，以及 2 次 GitHub Release 元数据读取。8 次 APK 下载全部完成，核对实际字节数、SHA-256、ZIP CRC、包名、版本代码、版本名、最低 SDK 和 APK 签名证书摘要。

更新请求使用 App 的实际参数：`platform=android`、`source=manual`、`version_name`、`sdk_int` 和 `variant`；不传设备 ID、账号或 Cookie。健康检查时限为 3 秒，自有更新检查为 6 秒，GitHub 清单为 15 秒。下载保持正常 TLS 校验、跟随跳转，单个文件最多等待 120 秒。源码中的 App 下载总时限为 10 分钟。

[结构化测试证据](test-results/2026-12-18-app-update-flow-retest.json)包含本次请求、响应、跳转、耗时、清单字段和 APK 核对结果。测试样本与临时检查程序位于本地 `outputs/update-flow-20261218-1235/`。

覆盖范围为服务接口和实际文件下载。Android 进程中的自动故障切换、偏好状态持久化、后台恢复、安装权限交互和系统覆盖安装尚未实测；相应流程判断结合当前客户端源码。证书摘要核对不代替系统 APK 签名算法验证。

## 四条线路结果

| 线路 | 更新检查或清单 | 标准版完整下载 | Android 5 版完整下载 | 文件核对 |
| --- | --- | --- | --- | --- |
| 主服务 | HTTP 200，`1.4.28 / 1428` | HTTP 200，17.10 秒 | HTTP 200，45.03 秒 | 清单或接口与 APK 一致 |
| 备用服务 | HTTP 200，`1.4.28 / 1428` | HTTP 200，12.03 秒 | HTTP 200，21.34 秒 | 清单或接口与 APK 一致 |
| GitHub 直连 | HTTP 200，`1.4.32 / 1432` | HTTP 200，1.52 秒 | HTTP 200，1.88 秒 | 清单或接口与 APK 一致 |
| gh-proxy.org | HTTP 200，`1.4.32 / 1432` | HTTP 200，1.01 秒 | HTTP 200，1.80 秒 | 清单或接口与 APK 一致 |

以上耗时来自并发采样，只说明本次请求完成情况，不用于比较线路速度。两条自有服务共用发布状态，当前为 `1.4.28 / 1428`；GitHub 与加速来源读取的最新发布为 `1.4.32 / 1432`。

## 主服务与备用服务检查更新

| 线路 | 健康检查地址 | 结果 | 耗时 |
| --- | --- | --- | --- |
| 主服务 | `https://hg.678120.cn:8888/healthz` | HTTP 200，`service=hongguoTvServer`、`status=ok` | 0.36 秒 |
| 备用服务 | `http://123.57.172.104/healthz` | HTTP 200，`service=hongguoTvServer`、`status=ok` | 0.10 秒 |

主服务 HTTPS 证书通过当前工作机信任链校验。更新检查对主备入口分别请求以下地址，并对同版本 `1428`、更高版本 `1432` 重复检查：

```text
/api/v1/update?versionCode=1427&platform=android&source=manual&version_name=1.4.27&sdk_int=26&variant=standard
/api/v1/update?versionCode=1427&platform=android&source=manual&version_name=1.4.27&sdk_int=21&variant=android5
```

| 线路 | 渠道 | 旧版本 `1427` | 同版本 `1428` | 更高版本 `1432` |
| --- | --- | --- | --- | --- |
| 主服务 | `standard` | `available=true` | `available=false` | `available=false` |
| 主服务 | `android5` | `available=true` | `available=false` | `available=false` |
| 备用服务 | `standard` | `available=true` | `available=false` | `available=false` |
| 备用服务 | `android5` | `available=true` | `available=false` | `available=false` |

全部响应为 HTTP 200，JSON 可解析，正确区分更新、无更新和禁止降级。标准版返回 `variant=standard`、最低 SDK 24；兼容版返回 `variant=android5`、最低 SDK 21，两种 APK 的链接、大小和 SHA-256 分离。兼容版装在 SDK 36 上时，两条服务仍返回兼容版，渠道保持正确。

主备目标版本、任务号 `428`、源码提交、包名、签名摘要、文件大小和 SHA-256 一致。

## APK 实际下载地址

| 来源 | 渠道 | 本次完整下载地址 | HTTP 状态 |
| --- | --- | --- | --- |
| 主服务 | `standard` | `https://hg.678120.cn:8888/api/v1/releases/1428/apk?variant=standard&task_id=428` | 200 |
| 主服务 | `android5` | `https://hg.678120.cn:8888/api/v1/releases/1428/apk?variant=android5&task_id=428` | 200 |
| 备用入口实际下载 | `standard` | `http://123.57.172.104/api/v1/releases/1428/apk?variant=standard&task_id=428` | 200 |
| 备用入口实际下载 | `android5` | `http://123.57.172.104/api/v1/releases/1428/apk?variant=android5&task_id=428` | 200 |
| GitHub 直连 | `standard` | `https://github.com/superhuluwa/hongguoTV/releases/download/build-v1.4.32-1432/hongguotv-kotlin-1.4.32.apk` | 200 |
| GitHub 直连 | `android5` | `https://github.com/superhuluwa/hongguoTV/releases/download/build-v1.4.32-1432/hongguotv-kotlin-1.4.32-android5.apk` | 200 |
| gh-proxy.org | `standard` | `https://gh-proxy.org/https://github.com/superhuluwa/hongguoTV/releases/download/build-v1.4.32-1432/hongguotv-kotlin-1.4.32.apk` | 200 |
| gh-proxy.org | `android5` | `https://gh-proxy.org/https://github.com/superhuluwa/hongguoTV/releases/download/build-v1.4.32-1432/hongguotv-kotlin-1.4.32-android5.apk` | 200 |

备用更新接口原始 `apk_url` 仍指向主域名 `https://hg.678120.cn:8888`。当前客户端通过 `AppServiceEndpoints.urlAt()` 按所选线路改写服务入口，保留路径、`variant` 和 `task_id=428`。本次对改写后的备用 IP 地址直接下载，两种 APK 均 HTTP 200，未跳回主服务，文件与主服务一致。直接使用接口原始链接仍会访问主服务，客户端应继续保留这层改写。

GitHub 和 `gh-proxy.org` 的 APK 地址均由本次实际读取的清单中的固定标签与文件名构造，然后完整下载；没有把 Release API 替代为客户端的更新来源。成功 APK 响应类型均为 `application/vnd.android.package-archive`，响应声明长度与实际文件一致。GitHub 跳转后的域名、加速来源的最终地址均符合客户端 HTTPS 域名允许名单。

## 文件完整性与安装包身份

| 版本 | 渠道 | 最低 SDK | 实际字节数 | 实际 SHA-256 |
| --- | --- | --- | --- | --- |
| `1.4.28` | `standard` | 24 | 1,528,329 | `ff733bf21d3121f74e9594d3608a04ed836d8943d9bde66d4e1f9ad4d399c4a8` |
| `1.4.28` | `android5` | 21 | 4,188,646 | `45ea3a55ddb9fb5a958bfceae4a8d5b662049d830f2f52560ed774f70b29be12` |
| `1.4.32` | `standard` | 24 | 1,537,237 | `637fea2cb26458f58f1c8e0c8bd395db798e2d7438d766a9b08ba86a3014537a` |
| `1.4.32` | `android5` | 21 | 4,198,527 | `2f60a4c5d4f43e4faba7373b281b848f73e00a6505a56501416b5c955997588c` |

8 个下载样本的 ZIP CRC、包名 `com.huluwa.nativeapp`、版本代码、版本名称和最低 SDK 均符合预期。主备文件与自有更新响应完全匹配；GitHub 与加速文件同时匹配 `update.json` 和 Release API 的大小与 SHA-256。同版本同渠道的主备文件一致，GitHub 直连和加速文件也一致。

全部样本都含 APK v2 签名块，提取到同一证书 SHA-256：

```text
6a96d222058b56059e45fc0507c347459aa6559e42b3e4f7601f2504be1f66a3
```

覆盖安装仍需要设备当前安装包具有相同签名，并由 Android 系统完成实际校验。

## GitHub 与加速更新清单

| 来源 | 实测清单地址 | HTTP 状态 |
| --- | --- | --- |
| GitHub 直连 | `https://github.com/superhuluwa/hongguoTV/releases/latest/download/update.json` | 200 |
| GitHub 直连 | `https://github.com/superhuluwa/hongguoTV/releases/download/build-v1.4.32-1432/update.json` | 200 |
| GitHub 直连 | `https://github.com/superhuluwa/hongguoTV/releases/download/build-v1.4.28-1428/update.json` | 404 |
| gh-proxy.org | `https://gh-proxy.org/https://github.com/superhuluwa/hongguoTV/releases/latest/download/update.json` | 200 |
| gh-proxy.org | `https://gh-proxy.org/https://github.com/superhuluwa/hongguoTV/releases/download/build-v1.4.32-1432/update.json` | 200 |
| gh-proxy.org | `https://gh-proxy.org/https://github.com/superhuluwa/hongguoTV/releases/download/build-v1.4.28-1428/update.json` | 404 |

`latest` 和固定 `build-v1.4.32-1432` 均已正常提供清单。GitHub 直连、`gh-proxy.org`、最新入口及该固定标签的清单字节一致，大小为 1,579 字节，SHA-256 为：

```text
27767699f16191fcfefabdff9b38c5184f59e1f8e84f0c72b272b5e058a88020
```

字段核对全部通过：`schema=1`、正确包名、版本 `1.4.32 / 1432`、固定标签、完整源码提交、两个渠道、准确文件名、最低 SDK、大小及 SHA-256；清单小于客户端 64 KiB 上限，两种 APK 均小于 128 MiB 上限。GitHub Release 的 `update.json` 附件大小和摘要也与本次下载一致。

GitHub `1.4.28` Release API 仍仅列出两种 APK，没有 `update.json`。相应固定标签在直连和加速地址均返回 404。该版本 APK 的 Release API 摘要与自有服务下载一致，阻塞点为固定版本清单缺失。

## 故障场景判断

以下按当前源码与本次真实接口结果判断，未对线上服务执行停服，也未在 Android 内注入故障。

| 场景 | 依据 | 判断 |
| --- | --- | --- |
| 主服务正常检查与下载 | 主服务检查返回正确更新信息，两种 APK 完整校验通过 | 接口与文件链路通过 |
| 主服务失败后改用备用 | 备用检查可独立访问，改写后的备用 APK 地址可直接下载且文件匹配 | 备用依赖通过，Android 自动切换待实测 |
| 主备检查均失败后从 GitHub 检查新版 | `latest` 清单可解析，`1432` 两种 APK 与清单一致 | GitHub 新版检查和下载依赖通过 |
| GitHub 直连失败后使用加速来源 | `gh-proxy.org` 返回相同的最新及固定版本清单，两种 APK 完整匹配 | 加速来源依赖通过，Android 自动切换待实测 |
| 已从自有服务选中 `1428`，主备 APK 下载再全部失败 | 客户端必须先取 `build-v1.4.28-1428/update.json` 并绑定原版本与哈希；两个来源都返回 404 | 该版本跨来源下载受阻 |
| 自有服务健康但返回没有更新 | 客户端正常结束检查，不再继续查询 GitHub | 自有服务发布 `1428` 时不会仅因 GitHub 有 `1432` 就提示升级 |

## 尚需处理与验证

1. 若要使自有服务当前 `1428` 目标也具备 GitHub 下载兜底，需要对对应任务补传清单；已确认对应构建任务为 `428`。可使用最新发布脚本执行 `bash scripts/publish-tv-release.sh --task-id 428`，保留已存在且匹配的 APK，并保持较新的 Latest。本次只做检查，没有执行补传。
2. 核对自有服务仍发布 `1428` 是否符合预期。如果希望用户正常收到 `1432` 或后续版本，需要通过既有发布流程对齐自有服务的目标版本。
3. 当前公开 APK `1.4.32` 对应源码提交 `8a33db2`，早于 GitHub 兜底代码和新域名配置；要让本次核对的客户端路由能力对用户生效，还需发布包含这些改动的新版 App。
4. 新版就绪后，在标准版和 Android 5 设备补做实际自动切换、恢复、持久化、权限授权及覆盖安装验证。
