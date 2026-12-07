# XZ Embedded

来源：tukaani-project/xz-embedded。固定提交 `52f2742ffcc8e19ad8fed94c03b8b16337b28bd0`，0BSD 许可。

保留构建所需的 LZMA2 解码、CRC32／CRC64／SHA256 校验、用户态配置及头文件，源文件未改。COPYING 和 AUTHORS 原样保留。

宿主的 ArtElfImage 在读取普通 ELF 符号表失败后，读取同一 libart.so 的 `.gnu_debugdata`，限额解压并解析其中的 ELF；地址始终使用原加载映像的基址。
