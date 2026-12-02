# 本地源码基线

服务器源码快照来自 `10.0.0.7:/opt/oh2p-aura-gateway/source`，生效代码取自该机运行中的 `oh2p-aura-gateway`。同步通过只读 SSH 完成。对容器的 `core/`、`config/`、启动入口和默认提示词进行逐文件比较，按容器内路径保存有差异的文件。

基础镜像为 `oh2p-aura-gateway:barge-in-pcm32`，平台 `linux/amd64`，运行时镜像 ID：

```text
sha256:4c93fb977d9b02aea8443a44dbaca7189cf28cf70c85dd531004818ae437a20d
```

本地 OH2P 基线为 `5a4894f`。运行中的 `aura.py`、`speaker-device.py` 与该版本一致。`SHA256SUMS` 用于核验本目录的源码快照和覆盖文件。

## 构建范围

OH2P 音箱的源码快照目录为 `upstream/oh2p-speaker/`。完整镜像把客户端和启动脚本放在 `/zongzhu-repo/oh2p-speaker/`，并提供 `zongzhu-speaker` 软链接供上游安装代码使用。

已有上述基础镜像时，可以用以下命令将覆盖文件做成镜像层：

```bash
docker build --platform linux/amd64 -f deploy/Dockerfile.overlay -t voice_bridge:baseline .
```

当前同步未执行容器构建或启动验证。上游 Dockerfile 保留用于研究。运行数据、配置 YAML、私有令牌、模型、固件二进制和音箱客户端二进制未同步。上游 Dockerfile 引用其中一些文件，因此从零构建前仍须核对并补齐获准使用的构建输入。现有部署依赖容器内的 `/zongzhu` 持久化挂载。

小智后端的 MIT 许可见 `upstream/xiaozhi-esp32-server/LICENSE`。外层网关代码和其他资产按各自来源核验许可后再对外分发。
