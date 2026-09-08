# 运营后台前端（admin-ui）编译与运行说明

管理后台采用 **Thymeleaf + Vite + Vue3 混合增强模式**：

- `Thymeleaf`（服务端渲染）负责首屏骨架：左侧菜单、顶栏面包屑、内容挂载点 `<div id="admin-app">`
- `Vue3 单文件组件`负责页面内全部局部交互，五个视图：数据概览 / 对话审计 / 问答管理 / 知识中心 / 模型管理
- `Vite` 把 Vue 代码编译打包成普通 JS/CSS，输出到 Spring Boot 的 `static` 目录；Thymeleaf 模板仅按固定文件名引用产物

源码目录：`hiox-server/admin-ui/`
构建产物输出：`hiox-server/src/main/resources/static/admin/`（Thymeleaf 引用 `/admin/assets/admin-app.js` 与 `/admin/assets/index.css`）

---

## 1. 目录结构

```
admin-ui/
├─ package.json          # 依赖与脚本（dev / build）
├─ vite.config.js        # 别名 @、dev 代理 8088、产物输出/命名
├─ index.html            # 开发宿主页（Vite Dev Server 独立调试用）
└─ src/
   ├─ main.js            # 入口：挂载 #admin-app，暴露 window.AdminUI.go() 供骨架导航
   ├─ App.vue            # 视图路由 + 同步侧栏高亮/面包屑
   ├─ styles.css         # 全站样式（含 Tailwind v4 与后台组件类）
   ├─ api.js             # fetch 客户端（Result 信封解包）+ XHR 上传
   ├─ store.js           # 共享状态（视图切换/Toast/上传卡/知识库缓存/跨视图动作）
   ├─ utils.js           # esc/格式化/SQL 列名映射/文档任务态
   ├─ components/        # StatCard / ToastHost / UploadCards / SearchBox
   └─ views/             # Overview / Conversations / Faq / Kb / Models 五个视图
```

## 2. 环境要求

- Node.js ≥ 20（开发机已验证 26.x）
- npm ≥ 10
- 后端 Spring Boot 服务在本机运行（默认联调端口 8088）

## 3. 首次准备

```bash
cd hiox-server/admin-ui
npm install
```

## 4. 构建（推荐：随 Maven 打包自动完成）

前端构建已接入 `hiox-server/pom.xml`（maven-antrun-plugin）：`mvn package` / `mvn spring-boot:run` 等任何走到
`generate-resources` 阶段的目标，都会先在 `admin-ui` 目录执行 `npm install` + `npm run build`，
随后产物由 maven-resources 自动拷入 `target/classes/static/admin/`——**无需手动拷贝**。

```bash
# 后端模块完整打包（自动先构建前端再打进 jar）
mvn package -DskipTests -pl hiox-server -am

# 调试前端、不想每次打包都跑 npm 时跳过
mvn package -Dadmin-ui.skip=true ...
```

若在 IDEA 里直接 Run Spring Boot 主类（不经过 Maven 生命周期），仍需先手动执行一次
`npm run build`（或任一条上方 Maven 命令）让 `target/classes/static/admin` 就绪。

手动单独构建前端：

```bash
cd hiox-server/admin-ui
npm install            # 首次 / 依赖变更后
npm run build          # 产物写入 src/main/resources/static/admin/assets/
```

- 产物为固定名（无内容散列）：`admin-app.js`、`index.css`，Thymeleaf 模板 `templates/admin/console.html` 直接引用
- **ESM 产物**：模板中以 `<script type="module">` 引入（普通 `<script>` 不会执行）
- 管理后台对模板/静态资源已禁用浏览器缓存，刷新即可看到最新产物

## 5. 开发模式（HMR 热更新）

后端启用 dev 开关，让 `/admin` 页面改从 Vite Dev Server 加载模块：

```yaml
# application.yml
admin-ui:
  dev: true
```

1. 启动 Vite Dev Server（端口 5175，已配置把 `/admin/api`、`/admin/models`、`/admin/kb`、`/admin/faq` 代理到 `http://localhost:8088`）：

```bash
npm run dev
```

2. 后端保持运行，浏览器访问 `http://localhost:8088/admin`：

- Thymeleaf 骨架仍由后端渲染
- 页面交互脚本改为从 `http://localhost:5175` 热加载——改 `src/**` 保存即生效，无需刷新

3. 不依赖后端时，可直接打开 `http://localhost:5175`（`index.html` 开发宿主页），走 Vite 代理联调接口。

## 6. 构建链与命名约定

`vite.config.js` 关键约定：

```js
build: {
  outDir: '../src/main/resources/static/admin',   // 直接进 Spring Boot static
  emptyOutDir: true,
  rollupOptions: { output: {
    entryFileNames: 'assets/admin-app.js',        // JS 固定名
    assetFileNames: (info) => info.name === 'styles.css'
      ? 'assets/index.css'                        // 主样式固定名（Thymeleaf 引用）
      : 'assets/[name][extname]',
  } },
}
```

> 注意：CSS 产物名当前为 `index.css`，由 rolldown 决定；模板引用必须与构建产物保持一致。若调整样式入口文件名或出现多 CSS chunk，请同步修改模板 `<link>`。

## 7. 视图与路由

骨架的五个菜单项通过 `window.AdminUI.go(view)` 通知 Vue 侧切换视图（`store.view`），`App.vue` 依据 `view` 渲染对应组件，并用 `watchEffect` 回写侧栏高亮与面包屑文案：

| 菜单 | view 值 | 组件 |
|---|---|---|
| 数据概览 | `overview` | `views/OverviewView.vue` |
| 对话审计 | `conversations` | `views/ConversationsView.vue` |
| 问答管理 | `faq` | `views/FaqView.vue` |
| 知识中心 | `kb` | `views/KbView.vue` |
| 模型管理 | `models` | `views/ModelsView.vue` |

## 8. 常见问题

- **改完页面不生效**：确认已 `npm run build` 且产物已同步到运行期 classpath；浏览器强刷（管理后台响应头已 `no-store`）。
- **页面能出骨架但 Vue 空白**：检查是否用了普通 `<script>` 引产物（须 `type="module"`）；查看浏览器 Console 报错。
- **接口 404/无法联调**：dev 模式确认后端在 8088 且代理前缀完整（`/admin` 下各 API 路径均被代理）。
- **样式冲突（如搜索框图标重叠等）**：优先复用 `components/SearchBox.vue` 等组件，避免自定义类与 Tailwind utility 互相覆盖。
