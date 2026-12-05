# Material 配色算法来源

固定上游：material-foundation/material-color-utilities，提交 `158b9c185a25c53fddd051cba811d542e6b94d68`。Apache-2.0。保留2021／2025规范及Tonal Spot、Vibrant、Expressive、Neutral所需Java源码与原版权。

仅将上游短包名加上 `dev.kuangjia.container.palette` 前缀以隔离管理器依赖；算法不变，不附带测试、示例或网站。

编译适配移除无运行时语义的Error Prone @Var／@CanIgnoreReturnValue注解及import，避免引入仅注解依赖。
