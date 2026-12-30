# Glance

面向 **Paper** 与 **Folia** 的轻量级现代 Minecraft 服务器与玩家数据分析插件，内置零外部依赖的 Web 数据面板、冷热分层存储、事件标注与 Plan 历史数据迁移能力。

## 核心特性

- **Paper / Folia 原生适配**：内置平台调度抽象，性能采样、数据库 IO 与 Web 服务均运行在独立线程，不阻塞主线程或区域线程；Folia 环境下支持按区域追踪热点 MSPT。
- **内置现代 Web 数据面板**：单页响应式界面，支持亮/暗主题切换、5 秒实时刷新与多时间窗口（`6h` / `24h` / `7d` / `30d`），包含四大视图：
  - **总览**：核心 KPI、当前在线玩家快选、在线人数趋势与事件节点叠加、热点区域/世界负载、近期告警与事件流。
  - **玩家档案**：名称搜索、状态筛选（全部 / 在线 / 活跃 / 新玩家 / 沉默流失）、多列排序，侧边抽屉查看会话历史、挂机占比、活跃等级、自定义 PAPI 指标及同 IP 关联账号。
  - **留存与时段**：次日与 7 日留存率（近 7/14/30 天）、`7 × 24` 全服活跃时段热力图、每日独立活跃与新增趋势。
  - **性能与区域**：TPS / 整体 MSPT / 最忙区域 MSPT 曲线（含 50ms 警戒线）、实时热点区域/世界负载排行、卡顿飙升/掉线潮/异常重启告警记录。
- **多数据库与冷热留存**：默认 SQLite 开箱即用，支持切换 MySQL / MariaDB；依赖通过 `plugin.yml` 的 `libraries` 自动加载，保持插件 JAR 轻量化。自动聚合永久保留的每日汇总表，并定时清理过期原始采样与明细，避免数据库无限膨胀。
- **隐私与访问控制**：玩家 IP 仅以加盐 SHA-256 哈希存储，不保存明文 IP；支持本机免登、管理员密码鉴权、公开只读模式（`public-read`）、游戏内一次性免密登录链接（Magic Link）以及反向代理头信任。
- **Plan 历史数据增量导入**：内置只读、幂等、增量的 Plan SQLite 导入器，一条命令即可合并历史玩家、会话与性能曲线并回填每日汇总。
- **自定义 PlaceholderAPI 指标**：软依赖 PlaceholderAPI，无需编写扩展，直接在配置中声明占位符即可展示在玩家详情页。

## 运行环境

- **服务端**：Paper / Folia 及衍生核心（`api-version: 1.21`，已声明 `folia-supported: true`）
- **Java**：Java 25（与项目编译工具链保持一致）
- **可选依赖**：[PlaceholderAPI](https://www.spigotmc.org/resources/placeholderapi.6245/)（用于采集自定义玩家指标）

## 快速开始

1. 从构建产物或 Releases 获取 `Glance-<version>.jar`，放入服务端 `plugins/` 目录并启动服务端。
2. 首次启动会在 `plugins/Glance/` 下生成 `config.yml`、`lang/zh_CN.yml` 与默认 SQLite 数据库 `glance.db`。
3. 默认 Web 面板监听在 `http://127.0.0.1:8810`（避开 Plan 默认的 `8804` 端口），本机可直接打开访问。
4. 如需公网访问，建议配合 Nginx/Caddy 反向代理，并在 `config.yml` 中开启 `web.auth-enabled: true` 与配置 `web.public-url`。
5. 修改配置后可在游戏内执行 `/glance reload` 热重载配置、语言与 Web 服务。

## 指令与权限

主指令为 `/glance`，简写别名 `/gl`。

| 指令 | 说明 | 所需权限 |
| --- | --- | --- |
| `/glance help` | 查看可用指令帮助 | `glance.use` |
| `/glance status` | 查看服务器实时状态、TPS/MSPT、热点负载与留存摘要 | `glance.use` |
| `/glance me` | 查看个人总游玩时长、挂机占比与活跃档案（仅玩家） | `glance.use` |
| `/glance player <玩家名>` | 查询指定玩家档案与同 IP 关联提示 | `glance.admin` |
| `/glance web` | 获取本机面板地址，或在鉴权模式下生成一次性免密登录链接 | `glance.admin` |
| `/glance mark <标题> [备注]` | 在趋势图时间轴上标注活动、更新或维护事件 | `glance.admin` |
| `/glance import-plan` | 从 `plugins/Plan/database.db` 增量导入 Plan 历史数据 | `glance.admin` |
| `/glance reload` | 重载配置文件、语言文件与 Web 面板 | `glance.admin` |

权限节点：

- `glance.use`（默认 `true`）：普通玩家基础查询权限。
- `glance.admin`（默认 `op`，自动包含 `glance.use`）：管理员查询、面板链接、事件标注、Plan 导入与重载权限。

## 配置说明

配置文件位于 `plugins/Glance/config.yml`，语言文件位于 `plugins/Glance/lang/zh_CN.yml`（使用 MiniMessage RGB 格式）。

### 核心配置项概览

```yaml
server:
  name: '我的生存服'        # 网页与游戏内展示的服务器名称
  timezone: 'Asia/Shanghai' # 统计与日汇总使用的时区

storage:
  type: 'sqlite'            # sqlite | mysql | mariadb
  sqlite-file: 'glance.db'
  mysql:
    host: '127.0.0.1'
    port: 3306
    database: 'glance'
    username: 'root'
    password: ''
    use-ssl: false
    max-pool-size: 6
    table-prefix: 'glance_'

web:
  enabled: true
  bind-host: '127.0.0.1'    # 默认仅监听本机；公网直连再改为 0.0.0.0
  port: 8810
  public-url: ''            # 对外访问地址，如 https://stats.example.com
  trust-proxy-headers: true
  auth-enabled: false       # 对外开放时请设为 true
  public-read: true         # 鉴权开启后是否允许未登录用户只读浏览
  admin-password: ''        # 留空将自动生成随机令牌至 plugins/Glance/.secrets/admin.token
  session-hours: 168
  magic-link-ttl-seconds: 300

sampling:
  sample-interval-seconds: 30
  session-flush-seconds: 60
  afk-threshold-seconds: 300
  spike-mspt-threshold: 55.0
  disconnect-wave-min-players: 5
  disconnect-wave-ratio: 0.45

retention:
  raw-samples-days: 30      # 原始性能采样保留天数
  raw-sessions-days: 90     # 原始会话明细保留天数（玩家汇总与每日统计永久保留）
  alerts-days: 30           # 告警记录保留天数
  track-ip-hash: true       # 是否保存加盐 SHA-256 IP 哈希用于小号关联

custom-metrics:
  enabled: true
  refresh-seconds: 120
  fields:
    balance:
      label: '持有余额'
      placeholder: '%vault_eco_balance_formatted%'
    group:
      label: '当前权限组'
      placeholder: '%luckperms_primary_group_name%'
```

### 从 Plan 迁移数据

1. 确保旧的 Plan SQLite 数据库文件位于 `plugins/Plan/database.db`。
2. 在游戏内或控制台执行 `/glance import-plan`。
3. 导入过程在后台单线程 IO 执行器中以只读方式读取 Plan 数据库，不会修改原文件；重复执行仅增量导入新增记录。

## Web REST API

Web 服务内置以下 JSON 接口（开启 `auth-enabled` 且 `public-read: false` 时需先登录获取会话 Cookie）：

| 方法与路径 | 说明 |
| --- | --- |
| `GET /api/meta` | 获取插件版本、平台、服务器名、时区与当前登录状态 |
| `POST /api/auth/login` | 使用管理员密码登录（JSON `{"password": "..."}`） |
| `POST /api/auth/logout` | 退出当前管理员会话 |
| `GET /api/auth/magic?token=...` | 消费 `/glance web` 生成的一次性免密令牌并跳转首页 |
| `GET /api/overview?range=24h` | 获取总览 KPI、在线趋势、热点负载、告警与事件（支持 `6h`/`24h`/`7d`/`30d`） |
| `GET /api/players?q=&filter=all&page=1&size=20&sort=last_seen&order=desc` | 分页查询玩家列表 |
| `GET /api/players/{uuid}` | 获取玩家详情、历史会话与自定义指标（登录后返回同 IP 关联） |
| `GET /api/retention?days=14` | 获取留存率、`7 × 24` 热力图与每日汇总 |
| `GET /api/events?days=30` | 获取事件标注列表 |
| `POST /api/events` | 新增事件标注（需管理员权限） |
| `DELETE /api/events/{id}` | 删除事件标注（需管理员权限） |
| `GET /api/alerts?limit=30` | 获取近期性能与掉线潮告警记录 |

## 开发与构建

### 构建插件 JAR

```bash
./gradlew jar
```

构建产物位于 `build/libs/Glance-<version>.jar`。

### 运行自动化测试

```bash
./gradlew test
```

如需验证真实 Plan 数据库导入，可传入测试库路径：

```bash
./gradlew test -Dglance.test.planDb=/path/to/Plan/database.db
```

### 启动本地 Web 面板预览

无需启动 Minecraft 服务端，可直接运行内置测试预览服务查看前端效果：

```bash
./gradlew previewWeb
```

支持通过系统属性指定端口或加载本地 Plan 数据库：

```bash
./gradlew previewWeb -Dpreview.port=8810 -Dpreview.planDb=/path/to/Plan/database.db
```
