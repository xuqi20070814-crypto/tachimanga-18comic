# Tachimanga / Mihon 扩展插件开发与自动构建执行指南 (目标源: 18comic.ink)

> **致 AI Agent 的执行说明**：
> 本指南是一份端到端的工程规范。你的任务是基于 Tachiyomi / Mihon / Tachimanga 扩展插件架构，为目标站点 `https://18comic.ink/` 开发一个独立的 Android `.apk` 图源插件，并配置 GitHub Actions 实现自动编译、签名以及 `index.min.json` 插件仓库索引的生成（架构参考 `LittleSurvival/copymanga-copy20` 与 `keiyoushi/extensions-source`）。
> 请严格按照以下阶段顺序执行，并在每一步完成后进行自我验证。

---

## 阶段一：环境检查与仓库脚手架初始化

Tachiyomi/Tachimanga 扩展依赖特定的 Gradle 构建脚本和 `extensions-lib`。**切勿从零手写底层 Gradle 依赖**，请采用成熟模板进行初始化。

### 1.1 环境要求检查
在终端执行以下检查，确保本地或 CI 环境具备：
- **JDK**: Java 17 (OpenJDK 17)
- **Android SDK**: `compileSdk = 34`, `buildToolsVersion = "34.0.0"`（若本地无 SDK，可仅完成代码编写，交由阶段五的 GitHub Actions 云端编译）
- **Git**: 用于拉取模板与推送代码

### 1.2 初始化项目结构
1. 克隆或参考 `keiyoushi/extensions-source`（或 `LittleSurvival/copymanga-copy20`）的基础构建框架（包含 `buildSrc/`、`gradle/`、`settings.gradle.kts`、`build.gradle.kts`、`lib-multisrc/` 等）。
2. 清理 `src/` 目录下所有无关的图源，仅保留或新建 `src/zh/jmcomic/` 目录。
3. 确保最终目录结构如下：

```text
.
├── .github/
│   └── workflows/
│       └── build_and_publish.yml    # 自动编译 APK 并发布到 gh-pages
├── gradle/
├── buildSrc/                        # 扩展编译插件逻辑
├── src/
│   └── zh/
│       └── jmcomic/
│           ├── build.gradle         # 插件元数据配置
│           ├── AndroidManifest.xml  # 清单文件
│           ├── res/
│           │   └── mipmap-xxhdpi/
│           │       └── ic_launcher.png  # 插件图标 (144x144)
│           └── src/eu/kanade/tachiyomi/extension/zh/jmcomic/
│               ├── JMComic.kt           # 核心爬虫逻辑
│               ├── ImageInterceptor.kt  # 图片切片反混淆拦截器
│               └── JMComicDto.kt        # 数据模型（如使用 API）
├── build.gradle.kts
├── settings.gradle.kts
└── gradle.properties
```

---

## 阶段二：配置扩展模块 (`src/zh/jmcomic`)

### 2.1 编写 `src/zh/jmcomic/build.gradle`
创建该文件并填入以下标准配置：

```groovy
ext {
    extName = '18Comic (Ink)'
    extClass = '.JMComic'
    extVersionCode = 1
    isNsfw = true
}

apply from: "$rootDir/common.gradle"
```

### 2.2 编写 `src/zh/jmcomic/AndroidManifest.xml`
```xml
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android">
    <application />
</manifest>
```

### 2.3 准备图标
在 `src/zh/jmcomic/res/mipmap-xxhdpi/ic_launcher.png` 放置一张 `144x144` 的 PNG 图标（可使用脚本生成一个带有 "JM" 字样的纯色图标作为默认图标）。

---

## 阶段三：编写核心爬虫逻辑 (`JMComic.kt`)

### 3.1 设计要求
1. **继承基类**：继承 `ParsedHttpSource()` 并实现 `ConfigurableSource` 接口。
2. **可配置域名**：`18comic` 镜像域名经常变动，必须在插件设置（`setupPreferenceScreen`）中提供 `EditTextPreference`，默认值为 `https://18comic.ink`，允许用户在 Tachimanga App 内随时修改域名而无需重新编译 APK。
3. **请求头伪装**：重写 `headersBuilder()`，添加合理的 `User-Agent` 和 `Referer: $baseUrl/`。

### 3.2 页面解析与选择器核验
> **Agent 动作**：如果当前环境具备网络访问能力，请先使用 `curl` 或无头浏览器请求 `https://18comic.ink/` 核实以下路径与 CSS 选择器是否发生变化；若无法访问，请先按以下 18Comic 标准 DOM 结构实现。

- **热门漫画 (`popularMangaRequest`)**:
  - URL: `$baseUrl/albums?o=mv&page=$page`
  - 列表项选择器: `div.list-col, div.thumb-overlay-albums`
  - 标题与链接: `a[href*="/album/"]`
  - 封面图: `img` 的 `data-original` 或 `src` 属性（注意处理懒加载占位图）
- **最新更新 (`latestUpdatesRequest`)**:
  - URL: `$baseUrl/albums?o=mr&page=$page`
  - 解析逻辑复用热门漫画
- **搜索 (`searchMangaRequest`)**:
  - URL: `$baseUrl/search/photos?main_tag=0&search_query=${Uri.encode(query)}&page=$page`
  - **特殊处理**：若用户直接输入纯数字（如 `422866`），可直接构造请求 `$baseUrl/album/$query/` 返回精准匹配的漫画。
- **漫画详情 (`mangaDetailsParse`)**:
  - 标题: `h1#book-name, h1.book-name`
  - 作者: `span[data-type="author"] a`
  - 标签 (Genre): `span[data-type="tags"] a`
  - 简介: `div.p-t-5.p-b-5:contains(敘述), div.p-t-5.p-b-5:contains(叙述)`
- **章节列表 (`chapterListParse`)**:
  - 单话本子通常没有多章节列表，需检查 `ul.btn-toolbar a[href*="/photo/"]`：
    - 若存在多个 `a` 标签，则遍历生成多章节列表（注意按发布顺序倒序排列，Tachiyomi 要求最新章节在顶部）。
    - 若不存在，则提取“开始阅读”按钮链接（如 `a.reading[href*="/photo/"]`）作为单章节（命名为“第1话”或“全一话”）。
- **阅读页图片列表 (`pageListParse`)**:
  - 提取 HTML 中所有漫画页图片：`div.scramble-page img.lazy_img, div.center.scramble-page img`
  - 获取 `data-original`（优先）或 `src` 属性。
  - **关键点**：在图片 URL 后附加或保留足够的信息（如章节 ID `aid` 和图片编号 `00001`），以便 `ImageInterceptor` 进行反混淆计算。

---

## 阶段四：实现图片切片反混淆拦截器 (`ImageInterceptor.kt`)

`18comic` 会将漫画图片在服务端纵向切割并倒序拼接，前端通过 Canvas 还原。必须在 OkHttp 客户端中挂载自定义 `Interceptor` 完成服务端图片的实时还原。

### 4.1 18Comic 反混淆核心算法
1. **触发条件**：仅拦截属于漫画正文的 JPG/WebP 图片（排除 `.gif` 动图和封面缩略图）。
2. **提取参数**：从图片 URL（格式通常为 `.../media/photos/{aid}/{imgName}.webp` 或 `.jpg`）中提取：
   - `aid` (Int): 章节 ID（例如 `422866`）
   - `imgName` (String): 不含后缀的文件名（例如 `00001`）
3. **计算切片数量 (`num`)**：
   - 若 `aid < 220980`：`num = 0`（无需还原，直接返回原图）
   - 若 `aid < 268850`：`num = 10`
   - 若 `aid < 421926`：计算 `MD5("$aid$imgName")` 的 32 位小写十六进制字符串，取最后一个字符的 ASCII 码值 `code`，`num = (code % 10) * 2 + 2`
   - 若 `aid >= 421926`：计算 `MD5("$aid$imgName")` 的 32 位小写十六进制字符串，取最后一个字符的 ASCII 码值 `code`，`num = (code % 8) * 2 + 2`

### 4.2 Kotlin 拦截器参考实现 (`ImageInterceptor.kt`)

```kotlin
package eu.kanade.tachiyomi.extension.zh.jmcomic

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

class ImageInterceptor : Interceptor {

    companion object {
        private const val SCRAMBLE_ID = 220980
        private val PHOTO_URL_REGEX = Regex("""/media/photos/(\d+)/(\d+)\.(jpg|jpeg|webp|png)""", RegexOption.IGNORE_CASE)
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url.toString()
        val response = chain.proceed(request)

        if (!response.isSuccessful) return response

        val match = PHOTO_URL_REGEX.find(url) ?: return response
        val aid = match.groupValues[1].toIntOrNull() ?: return response
        val imgName = match.groupValues[2]

        val num = getSliceCount(aid, imgName)
        if (num <= 0) return response

        val bodyBytes = response.body.bytes()
        val srcBitmap = BitmapFactory.decodeByteArray(bodyBytes, 0, bodyBytes.size)
            ?: return response.newBuilder()
                .body(bodyBytes.toResponseBody(response.body.contentType()))
                .build()

        val resultBitmap = descrambleImage(srcBitmap, num)
        srcBitmap.recycle()

        val outputStream = ByteArrayOutputStream()
        resultBitmap.compress(Bitmap.CompressFormat.JPEG, 90, outputStream)
        resultBitmap.recycle()

        val newBody = outputStream.toByteArray().toResponseBody("image/jpeg".toMediaType())
        return response.newBuilder()
            .body(newBody)
            .build()
    }

    private fun getSliceCount(aid: Int, imgName: String): Int {
        if (aid < SCRAMBLE_ID) return 0
        if (aid < 268850) return 10
        val hash = md5("$aid$imgName")
        val lastCharCode = hash.last().code
        val mod = if (aid >= 421926) 8 else 10
        return (lastCharCode % mod) * 2 + 2
    }

    private fun descrambleImage(src: Bitmap, num: Int): Bitmap {
        val width = src.width
        val height = src.height
        val result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)

        val remainder = height % num
        val baseSliceHeight = height / num

        for (i in 0 until num) {
            var sliceHeight = baseSliceHeight
            var dstY = baseSliceHeight * i
            var srcY = height - baseSliceHeight * (i + 1) - remainder

            if (i == 0) {
                sliceHeight += remainder
            } else {
                dstY += remainder
            }

            val srcRect = Rect(0, srcY, width, srcY + sliceHeight)
            val dstRect = Rect(0, dstY, width, dstY + sliceHeight)
            canvas.drawBitmap(src, srcRect, dstRect, null)
        }
        return result
    }

    private fun md5(input: String): String {
        val md = MessageDigest.getInstance("MD5")
        val digest = md.digest(input.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }
}
```

> **挂载方式**：在 `JMComic.kt` 中将拦截器加入 `client`：
> ```kotlin
> override val client: OkHttpClient = network.cloudflareClient.newBuilder()
>     .addInterceptor(ImageInterceptor())
>     .build()
> ```

---

## 阶段五：配置 GitHub Actions 自动编译与发布仓库

为了让 Tachimanga 既能直接安装 `.apk`，又能通过添加仓库 URL 自动接收更新，必须配置 GitHub Actions 生成 APK 及 `index.min.json`。

### 5.1 生成签名密钥（可选，建议配置）
在 CI 中若不配置正式签名，可使用 Debug 签名或通过 `keytool` 生成一个自签名 `keystore.jks`，并将其 Base64 编码后存入 GitHub Secrets（`SIGNING_KEY`, `KEY_ALIAS`, `KEY_STORE_PASSWORD`, `KEY_PASSWORD`）。

### 5.2 编写 `.github/workflows/build_and_publish.yml`
创建以下工作流文件，实现：编译 APK -> 提取元数据生成 `index.min.json` -> 发布到 `gh-pages` 分支。

```yaml
name: Build and Publish Tachimanga Extension

on:
  push:
    branches: [ main ]
  workflow_dispatch:

permissions:
  contents: write

jobs:
  build:
    runs-on: ubuntu-latest

    steps:
      - name: Checkout repository
        uses: actions/checkout@v4

      - name: Set up JDK 17
        uses: actions/setup-java@v4
        with:
          java-version: '17'
          distribution: 'temurin'

      - name: Setup Gradle
        uses: gradle/actions/setup-gradle@v3

      - name: Build Extension APK
        run: ./gradlew :src:zh:jmcomic:assembleDebug

      - name: Prepare Repo Directory
        run: |
          mkdir -p repo/apk repo/icon
          APK_FILE=$(find src/zh/jmcomic/build/outputs/apk/debug -name "*.apk" | head -n 1)
          APK_NAME="tachiyomi-zh.jmcomic-v1.4.1.apk"
          cp "$APK_FILE" "repo/apk/$APK_NAME"
          cp "src/zh/jmcomic/res/mipmap-xxhdpi/ic_launcher.png" "repo/icon/eu.kanade.tachiyomi.extension.zh.jmcomic.png"

      - name: Generate index.min.json
        run: |
          cat << 'EOF' > repo/index.min.json
          [
            {
              "name": "Tachiyomi: 18Comic (Ink)",
              "pkg": "eu.kanade.tachiyomi.extension.zh.jmcomic",
              "apk": "tachiyomi-zh.jmcomic-v1.4.1.apk",
              "lang": "zh",
              "code": 1,
              "version": "1.4.1",
              "nsfw": 1,
              "sources": [
                {
                  "name": "18Comic (Ink)",
                  "lang": "zh",
                  "id": "181818181818181818",
                  "baseUrl": "https://18comic.ink"
                }
              ]
            }
          ]
          EOF

      - name: Upload APK Artifact
        uses: actions/upload-artifact@v4
        with:
          name: jmcomic-apk
          path: repo/apk/*.apk

      - name: Deploy to GitHub Pages
        uses: peaceiris/actions-gh-pages@v4
        with:
          github_token: ${{ secrets.GITHUB_TOKEN }}
          publish_dir: ./repo
```

*(注：若项目中引入了官方 `repo-gen` 工具，建议替换上述手动生成 `index.min.json` 的步骤，以自动读取 APK 内的精确 `versionCode` 和 `sourceId`)*。

---

## 阶段六：验收标准与用户使用说明

### 6.1 Agent 交付前自检清单
- [ ] `JMComic.kt` 与 `ImageInterceptor.kt` 无 Kotlin 语法错误，import 完整。
- [ ] 支持在插件设置中动态修改 `baseUrl`（默认 `https://18comic.ink`）。
- [ ] `ImageInterceptor` 正确处理了 `aid` 阈值判断（`220980` / `268850` / `421926`）与 Canvas 切片重绘，且回收了临时 Bitmap 防止 OOM。
- [ ] `.github/workflows/build_and_publish.yml` 语法合法，能成功产出 `.apk` 和 `index.min.json`。
- [ ] 如果本地有 Android SDK，已运行 `./gradlew :src:zh:jmcomic:assembleDebug` 并验证构建通过（`BUILD SUCCESSFUL`）。

### 6.2 最终导入 Tachimanga 步骤（供用户操作）
1. 将代码推送至 GitHub 仓库，并在仓库 `Settings -> Pages` 中将源设置为 `gh-pages` 分支。
2. 等待 GitHub Actions 运行完成。
3. 打开 iOS 端的 **Tachimanga**：
   - **方式 A（推荐，支持自动更新）**：进入 `插件 (Extensions) -> 仓库 (Repositories) -> 添加仓库`，输入 `https://<你的GitHub用户名>.github.io/<你的仓库名>/index.min.json`，刷新后即可搜索安装 `18Comic (Ink)`。
   - **方式 B（本地安装）**：从 GitHub Actions 的 Artifacts 下载 `.apk` 文件传至手机，在 Tachimanga 中选择本地安装。