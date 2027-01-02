# z-search k8s 部署资产

本目录只提供可复现的部署清单：**不代跑、不改生产集群**。镜像构建后按 lead 仓 `006_部署方案/012_镜像供给纪律.md` 导入目标节点 containerd，并经 z-ops 通道发布。

当前清单镜像 tag 为 `z-search:20270102-bba534be5c`（以下单时的 main sha 生成）；在构建镜像后按最终 main sha 更新 tag 再导入，清单与节点 containerd 标签必须逐字一致。

## 端口（NodePort → 容器）

- `http`: `32120 -> 8891`

## 需预先创建的 Secret（只列 key 名，不含明文值）

- `z-search-secret（可选）`: `api-key`

## 备注

- 数据目录 `/data/z-search` 通过 PVC 持久化。
- `Z_SEARCH_API_KEY` 可选，配置后启用 API Key 校验。
