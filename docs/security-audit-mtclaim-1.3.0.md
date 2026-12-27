# 静态审计：签大帅 MtClaimLSP 1.3.0（io.github.linbailo.mtclaim）

> 提交说明：本 PR **只新增这一份审计文档，不改任何代码**。
> 原因是 `Xposed-Modules-Repo/io.github.linbailo.mtclaim` 的 `has_issues=false`，没有地方提 issue，
> 所以借 `byd-lsp` 这个作者自己的仓库把结果送到。**byd-lsp 的 `HookReceiver` / `StateReceiver` 是同一套写法，第 1、2 条同样适用，建议一起改。**

## 样本

| 项 | 值 |
| --- | --- |
| 文件 | `MtClaimLSP-1.3.0-20261227-release.apk`（436,238 B） |
| SHA-256 | `65994b9c9eda225dcf4bc9fa36ee75673394032b1965b044adc29f9a5781cbc5` |
| 包名 / 版本 | `io.github.linbailo.mtclaim` 1.3.0 (versionCode 20)，minSdk 26 / target 34 |
| 签名 | 自签 RSA-4096，v2+v3 有效（`CN=MtClaimLSP, OU=DSH, O=DSH, L=Beihai, ST=Guangxi, C=CN`） |
| 方式 | jadx + baksmali 双向核对（jadx 的控制流误报均回 smali 复核） |

先说结论里好的部分：**没有发现第三方回传服务器**，出网域名全部是美团 / 中国移动 / 小米 / 微信支付 / 顺丰官方域名，全 HTTPS，`usesCleartextTraffic=false`；webui 日志渲染有 `esc()` 转义；没有后门或动态加载代码。下面是真正需要处理的问题。

---

## 1.【高】微信进程里的指令通道是导出的，任意 App 可遥控模块

`hook/MtReceiver.java`：

```java
if (Build.VERSION.SDK_INT >= 33) {
    context.registerReceiver(broadcastReceiver, intentFilter, 2); // 2 = RECEIVER_EXPORTED
} else {
    context.registerReceiver(broadcastReceiver, intentFilter);    // 默认导出，无 permission
}
```

`IntentFilter` 挂了 `...action.CMD` 和 `...action.CONFIG`，**没有自定义 permission，也没有校验调用方 UID**。设备上任意普通 App：

```java
Intent i = new Intent("io.github.linbailo.mtclaim.action.CMD");
i.setPackage("com.tencent.mm");
i.putExtra("json", "{\"cmd\":\"signNow\",\"arg\":\"\"}");
sendBroadcast(i);
```

即可在微信进程内：反复触发签到（打爆 wx.login 配额）、`clearLogs` 清日志、`getCode` 指定任意 appid 取码、`appClaim` 抢定时点、`probeVersion` 强制重扫 dex。

更严重的是 `action.CONFIG`：

```
MtReceiver.applyConfig()
  → MtConfig.fromJson(外部 JSON)
  → WxCodeHook.setTableJson(versionTable)
  → WxVersionTable.load(str)            // 直接覆盖当前微信版本的条目
  → submitLogin():
        XposedHelpers.callStaticMethod(XposedHelpers.findClass(this.j1, classLoader),
                                       this.j1StaticMethod, new Object[0]);
```

**= 外部广播可以指定任意类名 + 任意无参静态方法，在微信进程（微信的 UID/权限）里执行**，后面还会 `newInstance` 构造并调用实例方法。最轻是崩微信。

修复建议：

- API 33+ 改 `RECEIVER_NOT_EXPORTED`（值 4）；
- 或注册时带自定义 signature 级 permission，发送端 `sendBroadcast(intent, perm)`；
- `applyConfig` 对 `versionTable` 做白名单：版本号必须 `\d+(\.\d+){1,3}`、类名必须 `com.tencent.mm.` 开头且落在当前发行版包前缀内、方法名限定单字母。

## 2.【高】模块 App 的 `StateReceiver` 也是 `exported=true` 且无 permission

Manifest 里挂了 15 个 action（`CONFIG_SYNC` / `LOG` / `LOGSNAP` / `MODULECFG` / `VERSION_TABLE` / `CLAIMRESULT` / `CODE` …），`android:exported="true"`，无 `android:permission`。任意 App 可：

- 发 `ACTION_CONFIG_SYNC` + 任意 JSON → 覆盖 App 侧配置（含 token/openId/passToken/sfCookie），`MainActivity.onResume()` 还会把它推给微信进程；
- 发 `ACTION_LOG` / `ACTION_LOGSNAP` → 往日志灌数据；
- 发 `ACTION_MODULECFG` / `ACTION_VERSION_TABLE` → 覆盖展示与版本表。

修复：`android:exported="false"`（App 自己用显式 Intent 照样能收），或加 `android:permission`。

## 3.【中高】APK 内置真实账号凭据，且默认拿它去签到

`core/MtDefaults.java` / `core/XmDefaults.java` / `core/MtConfig.java` 默认值含：

- 美团：`token`（`AgGdIXQ4rWXIx2ZnnnEfV_QgXulOQzola8ISfNMeEf9RhUFWUVgiy7RZQFUgz_6ZwNBrzTqGSseiCQAAAADcQAAA_ZEO8DC2WPO9lBweSV7L0vj5XVFFO7gkAtPLC1Yml3x_Q5vQcz4ElrxzbxEXR0Wc`）、`openId`（`oJVP50A5KdacQAnZ_XN9MJWy18Gg`）、`expoId`、`mtFingerprint`、`wmUuid`
- 小米：`xmPassToken`（`V1:dox9yZLwL/3p+FO5UKz…`）、`xmUserId`（`1024801630`）、`xmCUserId`（`T95vRDvG0w5OBbMkffDI1yzTl40`）、`xmDeviceId`、`xmWxUserInfo`（含 `encryptedData/iv/signature`，是某次真实 `wx.getUserInfo` 抓包）

README 写了「内置的账号相关默认值仅作首次种子」，但 `TaskExec.runMeituan()` 是**先拿缓存 token 直接领**，失败才取 code：

```java
if (mtConfig.token != null && !mtConfig.token.isEmpty()) {
    ClaimResult r = MtEngine.claim(mtConfig, mtConfig.token);
    if (r.ok) return TaskResult.ok(...);   // 直接结束，不走 wx.login
}
```

而 `TaskDefs.prepareAccount()` 在首次绑定（`credentialAccount` 为空）时**不清 token**（只有切换账号才清）。结果：新装用户第一次点签到，券领进 **APK 里写死那个美团账号**；小米签到同理用的是写死的 `passToken`。

修复：默认值全部置空；`prepareAccount()` 首次绑定也清一遍缓存凭据；这批凭据已随 APK 公开，按已泄露处理。

## 4.【中】WebView 桥把全量配置暴露给 JS，且没设 `WebViewClient`

`MainActivity.onCreate()`：`setJavaScriptEnabled(true)` + `setAllowFileAccess(true)` + `addJavascriptInterface(new WebBridge(this), "MtModule")`，**没有 `setWebViewClient`**。`WebBridge.getConfigJson()` 返回完整配置（token / passToken / sfCookie / openId…），`command(cmd,arg)` 可向微信进程发任意指令。

当前页面是本地 assets、无外链，暂不可直接利用；但一旦页面出现可跳转链接或注入 HTML，`file://` 页面 + 不拦导航 = 远程站点继承 `MtModule`。

修复：补 `setWebViewClient` 只放行 `file:///android_asset/`，`setAllowFileAccess(false)`，桥里不返回全量配置。

## 5.【中】配置明文落到外置存储

`AppStore.configFile()` 用 `getExternalFilesDir(null)`，把含全部 token 的 JSON 明文写到 `/sdcard/Android/data/io.github.linbailo.mtclaim/files/config.json`，`getConfigFilePath()` 还把路径回显到界面。

修复：只写私有目录，或外置只写脱敏副本。

## 6.【中】定时签到塞在 `goAsync()` 的 BroadcastReceiver 里，容易 ANR / 被杀

`AppAlarmReceiver` → `goAsync()` + 新线程跑 `AppRunner.run()`。链路里：取码有 20s 最小间隔（`TaskExec.MIN_CODE_GAP_MS`）、小米引擎 `Thread.sleep(13000)`、顺丰引擎几十个 1~1.5s sleep、四个任务取四次 code，总时长轻松过 60s；而广播接收器超时是前台 10s / 后台 60s → 大概率「实际签到了但上报丢了 / 被判 ANR」。

另外 `AppRunner.bringWechatToFront()` 里 `startService(com.tencent.mm.booter.CoreService)` 在 Android 8+ 后台必然抛异常（被 catch 吞），`startActivity` 从后台启动在 Android 10+ 基本被拦 → 多数机型闹钟到点拉不起微信，日志表现为 `模块没有应答`。

修复：换 `WorkManager` / 前台服务；或闹钟只发指令，由微信进程侧 `MtTask` 执行。

## 7.【低】其它

- `DexProbe.forEachDex()` 把微信每个 dex 整包 `readAll()` 成 `byte[]` 再扫，跑在微信主进程，低内存机有 OOM 风险；建议流式解析。
- 内置版本表只到 8.0.81，且 8.0.68 那条是 Play 版（`plugin.type.jsapi.auth`），国内版 8.0.68 会 `editionMatches()==false` 被迫走自动探测。
- `assets/wxcode_versions.json`（4.8 KB）无任何代码读取，是死文件（实际用的是 `WxVersionTableDefault.JSON`）。
- `MtScheduler.netDefers` 是 `static`，跨天不重置。

---

## 附：核对过、**不是** bug 的地方（避免重复排查）

- `MtEngine.claim()` 中「看似 i2 自增两次、只领一半券」的循环：smali 只有一条 `add-int/lit8`，正常；
- `XmEngine` 查 10 个 postId 的循环同样只自增一次；`headers()` 的 `+2` 是变参配对；
- `MtHttp/HttpSession.readAll()` 的「循环内 close 再 throw」是 jadx 对 try-with-resources 的还原错误；
- `MtTask.execute()` 里 `if (!manual) { … if (manual && allSigned) }` 的死分支是 jadx 嵌套画错；
- `WxCodeHook.diagnose()` 两条返回路径都有 `inFlight.set(false)`；`DexProbe.forEachDex()` 结尾 smali 有判空；
- 限频处理正确：命中 `errno=1003` 写 prefs 冷却 10 分钟；`TaskExec` 有 20s 间隔；重试退避 1/3/10/30/60 分钟 + 1 小时窗口 + 最多 12 次。

---

如需补丁，我可以按上面逐条给 diff（`AndroidManifest` 两处 `exported` + `MtReceiver.register` 权限 + `MtDefaults/XmDefaults` 清空 + `MainActivity` 补 `WebViewClient`）。
