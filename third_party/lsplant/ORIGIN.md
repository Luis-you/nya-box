# LSPlant 固定来源与兼容修正

基础提交：d8b5d1dbb664abc606644036822e4bb64547edf6，来源 LSPosed/LSPlant，LGPL-3.0。

保留NDK29/C++23头文件构建，不引入NDK30标准库模块迁移。回移下列已合入修正：

- a6599448f7506061599a728242d5f8056f9b763e
- e63893a481da37a7a51ce0583f13b9d2bedd22df
- b5156e44eb38096ec6bd238cfad472b7c74926d7
- 06bd3412d639d6b0d76fe6c7388066fe44e8963d
- 43fbc8732477e87102cffffec3e31b6a23492318
- cf1c67c257c4a7096c77d7eab729c2e85b7382cb

对应调用约定、内部Hook初始化发布及GC时序、UnHook的JNI编码顺序、Android13+访问标记和backup方法重名。e638的32位x86 raw trampoline片段未回移；本项目只构建ARM64/x86_64，均走自动初始化屏障。

另按上游issue #198的已确认错误路径，在DoHook前创建并检查backup全局引用，失败时释放，避免入口已替换却返回空备份。
