# App 更新与统计服务主备切换

主入口为 `http://taihe.678120.cn:8008`，备用入口为 `http://123.57.172.104`。
两条公网链路连接同一个本地 `hongguo-server`（宿主机 `8008` 端口），共用版本、APK 和统计数据；备用链路用于绕过主入口故障。

## FRP 映射

`frpc` 容器使用宿主机网络，配置文件为容器内 `/etc/frp/frpc.ini`，挂载自宿主机 `/vol1/1000/docker/frpc/frpc.ini`。
现有 frps 为 `123.57.172.104:7000`，HTTP 转发入口已监听公网 `80` 端口。
将 [映射片段](../deploy/frpc/hongguotv-update-backup.ini) 合并到现有配置，保留 `[common]` 及其他映射，然后热加载：

```bash
docker exec frpc /usr/bin/frpc reload -c /etc/frp/frpc.ini
```

新增代理把 Host 为 `123.57.172.104` 的 HTTP 请求转发到 `127.0.0.1:8008`，因此备用地址无需另加端口。
更改前应保留原配置备份。回退时仅删除 `[hongguotv-update-backup]` 段并再次热加载。

## App 路由

`AppServiceConnection` 在进程启动时后台读取独立 SharedPreferences `app-service-routing-v1`。
无缓存时优先主服务；已有备用状态时，冷启动直接访问备用服务，不再先等待主服务超时。

以下调用共享 `AppServiceRouter`：

- 冷启动和设置页检查更新：`GET /api/v1/update`。
- APK 下载：`GET /api/v1/releases/{versionCode}/apk`。
- 启动上报：`POST /api/v1/start`。
- 在线心跳：`POST /api/v1/heartbeat`。

网络异常、HTTP 错误或更新响应格式错误触发切换，同一请求最多追加一次尝试。
主入口失败立即记录备用状态，即使两端都暂时不可用，下次冷启动仍先走备用，并保留主服务恢复探测。
备用请求也失败时会尝试主入口，成功后立即切回。更新业务提示和本地存储错误不触发换线。
所有切换按代次接受结果，旧请求或旧探测不能覆盖较新的线路状态。

服务端可能仍把 `latest.apk_url` 生成为主入口地址，App 会将本服务的 APK 链接替换为当前线路，并保留路径、`variant`、`task_id` 等全部参数。
外部下载链接保持原样。下载中断后从另一入口重新下载完整文件，仍执行大小和 SHA-256 校验；不拼接两次下载内容。

## 主服务恢复

使用备用服务时，分别等待 **1、2、4、6、8 分钟**发起主服务探测，之后维持每 **8 分钟**一次。
这里的时间是相邻探测之间的间隔，失败一次再进入下一档。

探测直接请求主入口 `/healthz`，仅在响应声明 `service=hongguoTvServer` 且 `status=ok` 时恢复主线路，不跟随重定向。
探测不携带设备 ID、不检查更新、不增加启动统计。恢复后立即保存主服务状态，后续请求使用主入口，已开始的请求正常结束。

SP 保存 `active_endpoint`、`primary_probe_step`、`next_primary_probe_at` 和 `state_saved_at`。
再次启动会恢复剩余等待时间；已经到期的探测立即在后台发起，不阻塞启动请求。
网络超时和探测任务均在后台执行；进程退出后不常驻，系统休眠可能延后任务，下一次冷启动按已保存的时间继续。
