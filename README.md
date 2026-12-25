<div align="center">

# RpcPilot · RPC 脚本助手

**面向 Android 的 LSPosed RPC 抓包、步骤脚本编排与毫秒级定时任务工具**
Kotlin · Jetpack Compose · Material 3 · libxposed API 102

</div>

---

## 项目简介

**RpcPilot（RPC 脚本助手）** 是一个独立开发、完全重构并更名的 Android LSPosed 模块，包名 `io.github.rpcpilot.app`（源码包 `io.github.rpcpilot.*`），界面全中文、无任何旧品牌残留。

它通过 LSPosed 注入目标进程后直接调用宿主原生 RPC 桥（自动生成并携带 WUA 签名），提供从「抓包 → 生成脚本 → 调试 → 定时触发 → 查看报告与日志」的完整闭环。

> 本项目基于 GPL-3.0 开源协议发布。项目早期曾参考公开的 Sesame-AG 项目思路，现已完全改名为 RpcPilot 并重写全部界面与交互逻辑，与上游项目无任何隶属或关联。

## 界面预览

<table>
  <tr>
    <td align="center" width="33%"><img src="docs/screenshots/01-overview.jpg" width="260" alt="概览"/><br/><sub><b>概览</b> · 运行状态、下次定时、最近执行（仅 3 条 + 查看全部入口）</sub></td>
    <td align="center" width="33%"><img src="docs/screenshots/02-script-editor.jpg" width="260" alt="脚本编辑"/><br/><sub><b>脚本编辑</b> · 步骤卡片、一键格式化 JSON、定时策略入口</sub></td>
    <td align="center" width="33%"><img src="docs/screenshots/03-schedule.jpg" width="260" alt="定时抢购策略"/><br/><sub><b>定时抢购策略</b> · 三档预设、毫秒触发时刻、常用时刻一排 3 个</sub></td>
  </tr>
  <tr>
    <td align="center" width="33%"><img src="docs/screenshots/04-schedule-help.jpg" width="260" alt="使用说明"/><br/><sub><b>使用说明弹窗</b> · 分色分层逐项解释按钮与参数作用</sub></td>
    <td align="center" width="33%"><img src="docs/screenshots/05-capture.jpg" width="260" alt="RPC 抓包"/><br/><sub><b>RPC 抓包</b> · 单一总开关、导出 / 清空 / 录制点击</sub></td>
    <td align="center" width="33%"><img src="docs/screenshots/06-logs.jpg" width="260" alt="日志"/><br/><sub><b>日志</b> · 运行/脚本日志，本地持久保留，可复制/分享/导出/清空</sub></td>
  </tr>
  <tr>
    <td align="center" width="33%"><img src="docs/screenshots/07-all-runs.jpg" width="260" alt="全部执行记录"/><br/><sub><b>全部执行记录</b> · 概览「查看全部」进入，合并服务端与本地缓存</sub></td>
    <td align="center" width="33%"><img src="docs/screenshots/08-settings.jpg" width="260" alt="设置"/><br/><sub><b>设置</b> · Root 白名单、后台保活巡检、唤醒演练、深色主题</sub></td>
    <td align="center" width="33%"></td>
  </tr>
</table>

## 功能特性

### 1. RPC 抓包（只保留 ARIVER RPC）
- Hook `RpcBridgeExtension.rpc` 与 `DefaultBridgeCallback.sendJSONResponse`，请求与响应自动合并为**单条记录**，显示接口名、耗时、状态标签。
- 抓包页只有一个总开关「RPC 实时抓包」；支持搜索接口名/参数/返回关键字、按 成功响应 / 业务未达成 过滤。
- 「录制点击」：3 秒窗口内只保留期间触发的请求，方便一键捕获目标按钮对应的接口。
- 抓包详情：请求参数 / 响应内容切换、**美化格式化 / 紧凑单行**、复制、全屏查看、一键生成直达提交脚本、复制清洗后的业务参数 JSON。
- 抓包日志可导出为 JSON 文件、可清空、可持久化保留。

### 2. 脚本引擎与步骤卡片
- 支持步骤类型：**RPC 调用 / 条件判断 / 延时 / 循环块**；步骤卡片就地展开编辑，支持上移、下移、复制、删除。
- RPC 步骤支持重复窗口（`repeatMaxMs`，默认 `0` 表示单次）、重试间隔、并发包数 1~5（每发独立回调，任一成功取消其余）、成功后停止并锁定本步（写操作成功最多执行 1 次）。
- **演练模式**：开启后拦截写请求只打印参数、不真实发送。
- **JSON 参数一键格式化 / 压缩 / 放大编辑**；自动检测疑似时效字段并提示改为 `{{now}}` 或前置变量。
- 返回字段树点选：自动穿透 `resultData`，点击字段可「存为提取变量 / 设为成功条件 / 复制字段路径」。
- 成功判定支持：成功字段路径（如 `promotion.vouchers[0].actionUrl`，空值=非空即成功）、期望值、成功文本匹配、终止关键词；先判成功再判终止。
- 脚本列表支持：运行、演练、编辑、**复制JSON、复制副本、删除**。
- **一键粘贴导入**：支持完整脚本 JSON 或 `{methodName, requestData}` 接口配置格式，自动生成直达提交脚本。

### 3. 定时抢购策略
- 调度方式：**定点抢购（毫秒级 BURST）/ 每日 / 周计划 / Cron（6 段表达式）**。
- 三档一键预设（稳妥蹲守 / 均衡秒杀 / 激进连发），只改重试参数，不改接口与时间。
- 触发时刻支持 `HH:mm:ss.SSS` 毫秒精度；常用时刻**一排 3 个**，保存时自动记住最近 6 个。
- 参数：开抢偏移、重试间隔、**持续窗口（默认 0）**、单次超时、并发包数、提前预热；
- 逐项参数说明内置在顶栏「使用说明」彩色分层弹窗中。
- 高级熔断：成功文本/成功字段路径/期望值/终止关键词，未来 3 次触发预览。
- 定时精度保障：提前预热 Alarm + WakeLock + 进程内纳秒倒计时 + 兜底 Alarm + 去重；支持「预约 1 分钟唤醒演练」验证锁屏唤醒精度。

### 4. 日志模块
- 底部 5 个一级页面：**概览 / 脚本 / 抓包 / 日志 / 设置**，二级/三级页面自动隐藏底部 Tab。
- 日志分「软件运行日志」「脚本执行日志」两类：支持**复制全部、分享日志、保存日志文件、清空日志、格式化可读视图**。
- 应用侧日志保存在本 App 本地（`filesDir/app_logs.json`），与支付宝账号解绑；Hook 日志拉取后合并去重并持久保留，**只有手动点击清空才会删除**。

### 5. 报告与 JSON 美化
- 概览「最近执行」只展示最近 3 条，右侧「查看全部（N）」进入**全部执行记录页**；服务端记录与本地缓存合并，离线也能查看历史报告。
- 执行详情含总尝试次数、耗时、每步耗时与请求/响应报文；支持复制报告、分享报告、保存报告文件、全屏查看。
- 自研 **PrettyJsonBox**：JSON 语法高亮（键名绿、字符串橙、数字蓝、布尔/null 紫、括号灰）、行号栏、等宽字体、可横向滚动与选中复制，自动展开嵌套转义的 JSON，深浅主题自适应。

### 6. 界面与稳定性
- Material 3 风格：顶栏 Box 叠层让中文标题严格居中、状态栏/手势条安全区适配、胶囊操作按钮、FlowRow 自适应标签、网格按钮组防文字撑爆。
- 支持浅色 / 深色主题（状态栏图标自动变色）。
- 本地回环 HTTP 服务（端口 `18900 + userId`，仅 127.0.0.1）零依赖 `ServerSocket` 短连接实现 + 静态强引用 + 看门狗线程，避免被 GC 回收。
- Root 后台保活：设置页可一键写入电池/后台白名单；每 3 分钟巡检，断开时自动唤醒。

## 环境要求

| 项目 | 要求 |
|---|---|
| 系统 | Android 8.0+（开发测试于一加 Ace 5 · Android 15） |
| Root | KernelSU / Magisk 等 |
| 框架 | LSPosed（libxposed API 102+） |
| 目标应用 | 支付宝（`com.eg.android.AlipayGphone`） |
| 构建 JDK | JDK 21 |
| Android SDK | compileSdk 36，build-tools 36.0.0 |
| Gradle | 随仓库 Gradle Wrapper / Gradle 9.5.x |

## 构建

```bash
# 配置 local.properties 指向你的 Android SDK
# sdk.dir=C\:\\Android\\Sdk

./gradlew :app:assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

Windows 示例：

```powershell
$env:JAVA_HOME = "C:\path\to\jdk21"
$env:ANDROID_HOME = "C:\path\to\android-sdk"
.\gradlew.bat :app:assembleDebug --no-daemon
```

## 安装与使用

1. 安装 APK 后，在 LSPosed 管理器中启用模块并勾选作用域 **支付宝**，然后强行停止并重新打开支付宝。
2. 在 LSPosed 中把「系统框架」「支付宝」「本应用」加入隐藏列表（如有需要）。
3. 打开「RPC 脚本助手」：
   - **概览**：查看连接状态、下次定时、最近执行；点击报告卡片查看执行详情。
   - **脚本**：新建/粘贴导入脚本，编辑步骤、试跑、定时与运行。
   - **抓包**：在支付宝内操作对应页面即可自动捕获 RPC，点击记录查看报文或一键生成脚本。
   - **日志**：查看运行与脚本执行日志，支持导出分享与清空。
   - **设置**：白名单写入、后台保活开关、定时唤醒演练、深浅色主题。

## 目录结构

```
app/src/main/java/io/github/rpcpilot/
├── PilotApplication.kt            应用入口
├── app/                           HookClient、保活与 Root 工具
├── core/                          CaptureHooks/CaptureStore/ScriptEngine/PilotScheduler/PilotRpcChannel/PilotBridgeServer/RuntimeLog/CronUtil
├── hook/PilotHookEntry.kt         libxposed 模块入口
├── model/PilotModels.kt           脚本/步骤/调度模型
└── ui/                            Compose 界面：PilotMainActivity、PilotMainTabs、PilotEditors、PilotUiState、PilotUiWidgets、AppLog、PrettyJson
```

## 免责声明

本项目仅供学习、研究与个人自动化探索使用。请遵守所在地区法律法规及目标应用用户协议，不得用于任何违法用途。使用本工具产生的一切后果由使用者自行承担。

## 许可证

本项目基于 [GPL-3.0](LICENSE) 协议开源。
