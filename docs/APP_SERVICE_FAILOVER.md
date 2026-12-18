# App 更新与统计服务主备切换

主入口为 `https://hg.678120.cn:8888`，备用入口为 `http://123.57.172.104`。
两条公网链路连接同一个本地 `hongguo-server`（宿主机 `8008` 端口），共用版本、APK 和统计数据；备用链路用于绕过主入口故障。
更新检查、APK 下载、启动统计、心跳和恢复探测统一使用新主入口。服务端若仍返回迁移前的主入口或局域网 APK 地址，客户端会按当前线路改写，保留原路径和查询参数。

## FRP 映射

`frpc` 容器使用宿主机网络，配置文件为容器内 `/etc/frp/frpc.ini`，挂载自宿主机 `/vol1/1000/docker/frpc/frpc.ini`。
现有 frps 为 `123.57.172.104:7000`，HTTP 转发入口已监听公网 `80` 端口。
将 [映射片段](../deploy/frpc/hongguotv-update-backup.ini) 合并到现有配置，保留 `[common]` 及其他映射，然后热加载：

```bash
docker exec frpc /usr/bin/frpc reload -c /etc/frp/frpc.ini
```

新增代理把 Host 为 `123.57.172.104` 的 HTTP 请求转发到 `127.0.0.1:8008`，因此备用地址无需另加端口。
更改前应保留原配置备份。回退时仅删除 `[hongguotv-update-backup]` 段并再次热加载。

## 更新检查与下载

更新使用独立的 `AppUpdateConnection` 和 SharedPreferences `app-update-routing-v2`，默认来源顺序为：

1. 自有主入口 `https://hg.678120.cn:8888`。
2. 自有备用入口 `http://123.57.172.104`。
3. GitHub 直连。
4. `ghfast.top` 镜像。
5. `gh-proxy.org` 镜像。

GitHub 与两个镜像的顺序和参考项目 `N3urda/hongguoTV` 一致。清单和 APK 都支持相同的三条
应急线路；只读取自己的 `superhuluwa/hongguoTV` 仓库，不接收参考项目的安装包。

正常的“没有更新”和服务端明确返回的业务提示不会绕过到其他来源。网络异常、HTTP 错误、
响应协议不完整、渠道不匹配等错误才触发下一来源；所有来源均失败时，手动检查显示来源不可用，
不能显示“当前已经是最新版本”。冷启动检查仍静默失败，不阻塞页面启动。

## 本地状态与下次启动

检查与下载分别保存成功来源。每条来源记录最近成功、最近失败、连续失败次数、故障原因和下次
重试时间；下载故障还按版本、渠道和 SHA-256 隔离，某个缺失的 APK 不会把整个更新接口标成故障。
只有实际请求完成才保存成功，尝试切到备用但备用也失败时不会将其记录成可用。

健康记录有效期为 24 小时。下次启动先使用有效的成功检查来源，自动请求跳过仍在冷却的来源；
无有效记录时按默认优先级请求。设置页手动检查可主动重试冷却来源，每条最多尝试一次。
旧 `app-service-routing-v1` 的入口仅作为首次迁移的尝试提示，不代表已确认健康。

检查失败的冷却间隔为 1、2、4、6、8 分钟，之后每次 8 分钟。时间和状态持久化到 SP，重启后
继续使用剩余冷却时间；记录过期或系统时间回退导致记录失效时，重新按默认顺序判断。
并发请求使用请求代次，旧结果不能覆盖同一来源的新结果；较晚返回的镜像或备用成功也不能
覆盖已经恢复的更高优先级来源。

## 自有服务恢复

使用备用或任一 GitHub 来源时，后台安排更高优先级自有入口的恢复探测；自有入口存在失败记录
时也继续探测。没有冷却记录时尽快探测，否则等待已保存的重试时间。

先请求 `/healthz`，要求 `service=hongguoTvServer` 且 `status=ok`，不跟随重定向；通过后再请求
当前渠道的真实更新接口。只有更新接口正常响应或返回明确业务提示时，才确认更新线路恢复。
探测不携带设备 ID，不调用启动上报，不发布更新弹框。恢复只改变后续请求，不打断正在进行的
检查和下载。更新与统计恢复共用 5 秒内的健康检查结果，避免重复探测同一入口。

网络与持久化全部在后台执行，进程退出后不常驻。自有更新检查每条最多 6 秒，GitHub 清单每条
最多 15 秒，健康检查每条最多 3 秒。

## GitHub 清单与安装包

固定读取公开 Release 附件，不依赖自有后端或 GitHub REST API：

```text
https://github.com/superhuluwa/hongguoTV/releases/latest/download/update.json
https://ghfast.top/https://github.com/superhuluwa/hongguoTV/releases/latest/download/update.json
https://gh-proxy.org/https://github.com/superhuluwa/hongguoTV/releases/latest/download/update.json
```

`update.json` 使用 schema 1，包含 `packageName`、`versionName`、`versionCode`、`tag`、
`sourceCommit`、`notes` 和 `variants`。`variants.standard` 与 `variants.android5` 各自记录
`name`、`minSdk`、`size` 和 `sha256`。清单最多 64 KiB，安装包最多 128 MiB。
客户端固定仓库和文件命名规则，只按 `versionCode` 判断是否更新，保持现有渠道选择规则。

自有来源下载失败后，使用目标版本的 `build-v<versionName>-<versionCode>` 标签读取清单，
不使用可能已经变更的 `latest`。版本、渠道、最低系统、大小和 SHA-256 必须与原目标完全一致，
缺少可靠校验信息或没有发布对应安装包时拒绝跨来源下载。用户再次点击下载时可以重试冷却来源。

换线后清理临时内容并从头下载，不拼接不同来源的数据。APK 保存到内部目录，经 FileProvider
交给系统安装器；完整文件可复用，但再次安装前仍检查包名、版本、最低系统和签名。Android 5/6
无法通过该系统 API 读取 APK 最低 SDK 时，由清单与哈希绑定渠道，再由系统安装器检查最低 SDK。
未知来源安装权限的自动续装流程保持原样。

GitHub 和镜像只使用独立 HTTPS 客户端，不携带设备 ID、账号或 Cookie；初始请求固定当前仓库，
重定向仅允许 GitHub 已知下载域名及这两个镜像。只有支持该机制的客户端才能使用应急更新；
旧客户端需先通过原有服务或手动覆盖安装升级一次，且正式 Release 必须已上传 `update.json`。

## 启动统计与心跳

`AppServiceConnection`、`AppServiceRouter` 和 `app-service-routing-v1` 继续只负责自有主备统计服务。
启动上报与心跳不会发送到 GitHub 或镜像，心跳成功不会改写更新检查或 APK 下载的健康记录。
统计路由在主入口故障后尝试备用，按 1、2、4、6、8 分钟间隔检查主入口，之后每 8 分钟一次，
健康恢复后切回。SP 保存统计入口、探测档位和下次探测时间。
