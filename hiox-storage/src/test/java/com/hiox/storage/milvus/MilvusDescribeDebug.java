package com.hiox.storage.milvus;

import io.milvus.client.MilvusServiceClient;
import io.milvus.param.ConnectParam;
import io.milvus.param.collection.DescribeCollectionParam;
import io.milvus.grpc.DescribeCollectionResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** 临时诊断：打印服务器上集合的真实 schema（MILVUS_IT=true 时运行）。 */
class MilvusDescribeDebug {

    @Test
    @EnabledIfEnvironmentVariable(named = "MILVUS_IT", matches = "true")
    void describeCollections() {
        var client = new MilvusServiceClient(ConnectParam.newBuilder()
                .withHost(System.getenv().getOrDefault("MILVUS_HOST", "172.16.36.45"))
                .withPort(Integer.parseInt(System.getenv().getOrDefault("MILVUS_PORT", "19530")))
                .build());
        for (String c : new String[]{"faq_knowledge", "faq_knowledge_it"}) {
            var r = client.describeCollection(DescribeCollectionParam.newBuilder()
                    .withCollectionName(c).build());
            if (r.getStatus() != 0) {
                System.out.println("[debug] " + c + " → 不存在 (" + r.getMessage() + ")");
                continue;
            }
            DescribeCollectionResponse resp = r.getData();
            System.out.println("[debug] " + c + " ↓");
            resp.getSchema().getFieldsList().forEach(f -> {
                String params = f.getTypeParamsList().stream()
                        .map(kv -> kv.getKey() + "=" + kv.getValue())
                        .reduce((a, b) -> a + "," + b).orElse("");
                System.out.println("    " + f.getName() + " type=" + f.getDataType()
                        + (params.isEmpty() ? "" : " " + params));
            });
        }
        client.close();
    }
}