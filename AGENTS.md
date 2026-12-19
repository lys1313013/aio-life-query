# AIO Life Query

- 遵守[主仓库规范](../AGENTS.md)，独立克隆时参阅[在线规范](https://github.com/lys1313013/aio-life/blob/main/AGENTS.md)。保留未提交工作，提交和推送分别按用户授权执行。
- 遵循主仓库[测试时机](../AGENTS.md#测试时机)。日常开发、交付和 Git 提交前默认只审阅代码与差异，不主动跑测试、构建、全量静态检查、E2E 或浏览器验收。对具体功能有疑问或排查故障时，只验证相关用例或场景。用户明确指定时按其要求执行。
- 常规测试、打包和运行环境检查交给推送后的 [GitHub Actions](.github/workflows/docker-publish.yml)。本地专项验证按 [README](README.md#构建与本地验证) 使用隔离环境。
