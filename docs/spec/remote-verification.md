# 从 hmm 开发 Petrel

hmm 的日常副本是 `~/Projects/petrel`。在这份副本改代码、推进 Anvil 任务和提交。开发中的验证由 mba 上的 `~/Projects/petrel-verify-hmm/repo` 执行，设备通过 keystone 自己的 adb 访问。mba 日常副本仍可直接开发。

## 构建和验机

| 在 hmm 的仓库根目录运行 | 结果 |
|---|---|
| `scripts/remote-verify run android` | 在 mba 跑 `go vet ./...`、`go test -count=1 ./...`，构建双 ABI 的 debug APK 并重跑 JVM 单测。APK、版本信息和 JUnit XML 随回执返回 hmm。 |
| `scripts/remote-verify run android-smoke --param PETREL_SMOKE_SERIAL=emulator-5554` | 对 keystone 上已在线的指定设备运行原有的安装、启动、崩溃检查和截图脚本。模拟器用 a35 的实际 serial，真机用本机说明里登记的 serial。验收时查看本轮截图。 |
| `scripts/remote-verify status <run-id>` | 断线后查原来那一轮，完成时取回结果。 |

回执在 hmm 的 `build/remote-verify/<run-id>/result.json`。构建产物在同轮的 `out/app-debug.apk`，截图在 `artifacts/app/build/smoke/`。源码快照包括暂存、未暂存和未被 Git 忽略的新文件。回执里的 `valid_for_current_source` 为 true 时，本次通过对应当前工作树。配置、签名材料和设备状态沿用原来的私有位置。

从 hmm 封存后的部署按 `AGENTS.md` 的 Local Deploy。查看回执里的步骤退出码和部署日志末尾的 VPN 状态。设备离线时，部署脚本退出 10，外层返回动作失败；已归档的侧载包在 mba 的部署目录。公开发布继续走原有的 Release 流程。

## 执行环境与版本号

hmm 使用已安装的公共 `agent-remote-verify` 内核。mba 需要已登录的 macOS 图形会话、JDK 17、Android SDK、指定 NDK 与 Go/gomobile。mba 上的 SSH 别名 `petrel-keystone` 指向设备主机，连接方式在维护者本机说明里。动作共用 mba 构建锁，涉及设备的动作还按 keystone 的 adb serial 取锁。共用设备前也要确认其他独立的测试没有在用。

公共内核在隔离副本给快照创建一个临时提交。Petrel 按提交个数算 versionCode，所以构建时用临时 Git 目录把 HEAD 指回发起提交，并保留发起副本的已跟踪改动判定。Gradle、冒烟和部署都用原有的版本规则。验证副本仍由公共内核核对。

## 换机器与交接

mba 与 hmm 的日常副本共用 `origin/main`。开工前查 Petrel 的 Anvil 状态并同步上游，一次从一份副本推进任务。两台的 pre-push 与 Anvil 的 done 检查都登记了这两份日常副本；未提交或未跟踪的工作会阻止交付。mba 的验证副本仅用于构建和测试。
