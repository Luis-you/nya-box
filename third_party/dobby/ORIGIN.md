# Dobby 来源与本地修正

基础提交9c85e74f92eda36b99ddb0fddb17a9df2278a4d3，来源jmpews/Dobby，Apache-2.0。

保留既有NDK29头文件修正。回移已合入的eb91afecac0e799f0090471450de660dc3bd2e37，修正x86_64短条件跳转重定位错误opcode。

另核对开放PR #306（bc89be336921e83238d701ac2dfad54201e8a7c9）与本地分配器，确认MAP_FIXED会覆盖已有映射。固定地址申请使用MAP_FIXED_NOREPLACE，旧内核或不支持该标志时按地址提示并核对实际地址；地址不符立即释放，返回失败。当前旧版NearMemoryAllocator已处理申请失败返回，无需引入新版头文件中的FATAL分支补丁。

没有整包替换Dobby；后续大规模架构重构及iOS相关改动未纳入。原版权和许可保持。
