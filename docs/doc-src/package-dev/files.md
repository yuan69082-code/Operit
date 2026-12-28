# API 文档：`files.d.ts`

`files.d.ts` 描述的是 `Tools.Files` 命名空间。它是包内最常用的文件系统工具之一，可用于读写、搜索、移动和下载文件。

## 作用

当前定义覆盖：

- 目录遍历与文件读取。
- 文本 / 二进制写入。
- 删除、移动、复制、建目录。
- 文件搜索、正则检索、上下文检索。
- 获取文件信息、应用 AI diff、压缩解压、打开分享、下载。

## 基本类型

### `FileEnvironment`

```ts
type FileEnvironment = 'android' | 'linux'
type FileReadEnvironment = FileEnvironment | `repo:${string}`
```

文件读取默认在 `android`。已授权仓库的路径要配合实际的 `repo:<id>` 环境使用，续读时沿用同一路径、环境和页段。

### `ApplyFileType`

```ts
type ApplyFileType = 'replace' | 'delete' | 'create'
```

用于 `Tools.Files.apply()`。

## 运行时入口

```ts
Tools.Files
```

## 主要 API

### 目录与读取

#### `list(path, environment?)`

列出目录内容，返回 `DirectoryListingData`。

#### `read(path)` / `read(options)`

```ts
read(path: string): Promise<FileContentData>
read({ path, environment?, intent?, direct_image?, start_page?, end_page? }): Promise<FileContentData>
```

不指定页码仍调用 `read_file_full`，保留原来的全文读取、`intent` 和 `direct_image` 选项。指定 PDF 的 `start_page` 或 `end_page` 时调用 `read_file`，返回带页标和行号的预览。起止页从 1 开始，均包含在内。省略起始页表示从第一页开始，省略结束页表示读到末页。

#### `readPart(path, startLine?, endLine?, environment?)` / `readPart(options)`

按行读取，返回 `FilePartContentData`。默认从第 1 行开始，每次默认读取 200 行，指定结束行时包含该行。长行按回执里的 `start_line` 和 `start_column` 续读。列号按 UTF-16 代码单元计数，从 1 开始。PDF 行号以所选页段的正文为准。

```ts
const options = { path: '/report', environment: 'repo:sample', start_page: 2, end_page: 2 } as const
const preview = await Tools.Files.read(options)
const part = await Tools.Files.readPart({ ...options, start_line: 3, end_line: 8 })
```

#### `readBinary(path, environment?)`

读取二进制文件，返回 `BinaryFileContentData`，内容字段为 Base64。

### 写入与修改

#### `write(path, content, append?, environment?)`

写入文本，可选追加。漏传 `content` 会在写入前失败。覆盖为空需要明确传入空字符串。

#### `writeBinary(path, base64Content, environment?)`

写入 Base64 编码的二进制内容。漏传 `base64Content` 会在写入前失败，显式空字符串表示零字节。

#### `apply(path, type, old?, newContent?, environment?)`

```ts
apply(path, 'replace' | 'delete' | 'create', old?, newContent?, environment?)
```

说明：

- `replace` / `delete` 通常需要 `old` 精确匹配。
- `create` / `replace` 通常需要 `newContent`。
- 返回 `FileApplyResultData`，里面包含 `operation` 与 `aiDiffInstructions`。

#### `create(path, newContent, environment?)`

创建新文件。

- 内部等价于 `apply(path, 'create', undefined, newContent, environment)`。
- 返回 `FileApplyResultData`。

#### `edit(path, oldContent, newContent, environment?)`

编辑已存在文件。

- 内部等价于 `apply(path, 'replace', oldContent, newContent, environment)`。
- 返回 `FileApplyResultData`。

### 删除、移动、复制

#### `deleteFile(path, recursive?, environment?)`

删除文件或目录。

#### `move(source, destination, environment?)`

移动文件。

#### `copy(source, destination, recursive?, sourceEnvironment?, destEnvironment?)`

支持跨环境复制，是 `files.d.ts` 里很重要的一点。

#### `mkdir(path, create_parents?, environment?)`

创建目录。

### 搜索与信息

#### `exists(path, environment?)`

检查路径是否存在，返回 `FileExistsData`。

#### `info(path, environment?)`

获取详细文件信息，返回 `FileInfoData`。

#### `find(path, pattern, options?, environment?)`

按文件名 / 模式搜索，返回 `FindFilesResultData`。

#### `grep(path, pattern, options?)`

```ts
grep(path, pattern, {
  file_pattern?,
  case_insensitive?,
  context_lines?,
  max_results?,
  environment?
})
```

做正则级内容检索，返回 `GrepResultData`。

#### `grepContext(path, intent, options?)`

按意图做语义相关内容检索，返回 `GrepResultData`。

### 压缩、打开、分享、下载

#### `zip(source, destination, environment?, include_root_directory?)`

压缩文件或目录。

- `include_root_directory` 仅在 `source` 为目录时生效。
- 默认 `true`：压缩包内会保留源目录名作为顶层目录。
- 传 `false`：只压缩目录内容本身，不额外套一层顶层目录。

#### `unzip(source, destination, environment?)`

解压归档文件。

#### `open(path, environment?)`

调用系统处理器打开文件。

#### `share(path, title?, environment?)`

分享文件给其他应用。

#### `download(url, destination, environment?, headers?)`

从 URL 下载文件。

#### `download(options)`

```ts
download({
  url?,
  visit_key?,
  link_number?,
  image_number?,
  destination,
  environment?,
  headers?
})
```

这个重载说明下载不仅可以直接给 URL，也可以配合 `visit_web` 结果里的 `visit_key` 与链接序号继续下载。

## 示例

### 读取文本文件

```ts
const file = await Tools.Files.read({
  path: '/sdcard/notes/todo.txt',
  environment: 'android'
});
console.log(file.content);
```

### 读取部分行号

```ts
const part = await Tools.Files.readPart('/sdcard/app.log', 1, 80);
console.log(part.content);
```

### 跨环境复制

```ts
await Tools.Files.copy(
  '/sdcard/input.txt',
  '/tmp/input.txt',
  false,
  'android',
  'linux'
);
```

### 搜索代码

```ts
const matches = await Tools.Files.grep('/workspace', 'toolCall\\(', {
  file_pattern: '*.ts',
  context_lines: 2,
  max_results: 20,
  environment: 'linux'
});
```

### 应用替换补丁

```ts
await Tools.Files.apply(
  '/sdcard/demo.txt',
  'replace',
  'old text',
  'new text'
);
```

## 返回值

本文件主要使用以下结果类型：

- `DirectoryListingData`
- `FileContentData`
- `BinaryFileContentData`
- `FilePartContentData`
- `FileOperationData`
- `FileExistsData`
- `FindFilesResultData`
- `FileInfoData`
- `FileApplyResultData`
- `GrepResultData`

## 相关文件

- `examples/types/files.d.ts`
- `examples/types/results.d.ts`
- `docs/doc-src/package-dev/results.md`
