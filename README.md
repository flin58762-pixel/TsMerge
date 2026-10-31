# TS 切片合成器（TsMerge）

把 m3u8 / 一批 `.ts` 切片离线合并成一个 mp4。内置静态 ffmpeg，**全离线、无网络权限、无第三方依赖**。

## 功能

- 用系统文件选择器（SAF）选一个目录，**MT 管理器可以在「打开方式」里接管这个选择器**
- 自动识别目录里的 `index.m3u8`；没有 m3u8 就按文件名自然排序（`0000`, `0001`…`0100`）用 concat 拼接
- 流复制合成（`-c copy`），不转码，速度快、画质无损
- 输出保存到 `内部存储/Download/<名字>.mp4`
- 自带「自检」按钮，可查看内置 ffmpeg 版本

## 目录结构

```
TsMerge/
├─ .github/workflows/build.yml     # GitHub Actions 云端构建
├─ settings.gradle
├─ build.gradle
├─ gradle.properties
├─ .gitignore                      # app/src/main/assets/ffmpeg 不入库
└─ app/
   ├─ build.gradle
   └─ src/main/
      ├─ AndroidManifest.xml
      ├─ assets/                   # 构建时由 CI 下载 ffmpeg 进来
      ├─ java/com/tsmerge/MainActivity.java
      └─ res/layout/activity_main.xml
```

## 云端构建（推荐）

1. 在 GitHub 新建一个仓库（public / private 都行）
2. 把本目录**全部文件**（包括 `.github` 目录，注意要显示隐藏文件）上传到仓库根目录
3. 打开仓库的 **Actions** 页面 → 左侧 `Build APK` → 右侧 **Run workflow** → 运行
   （也可以不管，push 到 `main` 分支会自动触发）
4. 等 3～5 分钟，构建完成后在该次运行的页面底部 **Artifacts** 里下载 `TsMerge-apk.zip`
5. 解压得到 `TsMerge-release.apk`，装到手机上

构建时会自动做这几件事：

- 装 JDK 17 + Gradle 8.7
- 从 `hzw1199/Android-FFmpeg-Prebuilt` 下载 arm64-v8a 的静态 `ffmpeg`（约 15 MB）到 `app/src/main/assets/ffmpeg`
- `gradle assembleRelease`
- 上传 APK

## 本地构建（需要自己补 ffmpeg）

```bash
mkdir -p app/src/main/assets
curl -L -o app/src/main/assets/ffmpeg \
  https://raw.githubusercontent.com/hzw1199/Android-FFmpeg-Prebuilt/main/ffmpeg-8.1.1/bin/ffmpeg
chmod +x app/src/main/assets/ffmpeg
gradle assembleRelease
```

## 使用说明

1. 打开 App → 点「① 选择文件夹」
   - 系统会弹出文档选择器；如果装了 MT 管理器，可以在弹窗里选「MT 管理器」作为选择器，用它的双栏界面挑目录
2. 选中放 `.ts` 切片的目录（里面最好有 `index.m3u8`）
3. 可选：填一个输出文件名，留空则用文件夹名
4. 点「② 开始合成」，等进度条走完
5. 成品在 `内部存储/Download/`，文件名 `<名字>.mp4`

## 实现要点

- `targetSdk 28`：Android 10+ 对 `targetSdk >= 29` 的应用禁止在可写数据目录里执行二进制（W^X）。固定在 28 就能直接从 `getFilesDir()/ffmpeg` 执行内置 ffmpeg。
- 首次运行把 `assets/ffmpeg` 释放到 `getFilesDir()/ffmpeg`，然后 `setExecutable(true)`；执行失败会退到 `nativeLibraryDir/libffmpeg.so`（为将来升 targetSdk 预留）。
- SAF 返回的是 `content://`，ffmpeg 读不了，所以先把切片复制到 `getExternalFilesDir()/work/`，合成完再删掉。**需要一份等于源文件大小的临时空间**。
- 合成参数：

```
ffmpeg -y -hide_banner [ -allowed_extensions ALL -i index.m3u8 | -f concat -safe 0 -i list.txt ] \
       -c copy -bsf:a aac_adtstoasc -movflags +faststart out.mp4
```

## 已知限制

- 只内置了 **arm64-v8a** 的 ffmpeg，x86 设备跑不了
- APK 用 debug 签名，ColorOS 安装时可能提示「未知来源 / 风险应用」，属正常
- 合成时进度条基于 `time=` 粗估，不精确
