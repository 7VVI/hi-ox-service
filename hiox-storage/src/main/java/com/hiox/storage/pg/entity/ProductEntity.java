package com.hiox.storage.pg.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

/** product 行实体（specs 为 jsonb 文本）。 */
@TableName("product")
public class ProductEntity {

    @TableId
    private String sku;
    private String name;
    private String category;
    /** JSON 文本（对象），写入时经 stringtype=unspecified 由 PG 转 jsonb。 */
    private String specs;
    private String imageUrl;
    private String detailUrl;
    private String status;

    public String getSku() { return sku; }
    public void setSku(String sku) { this.sku = sku; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getCategory() { return category; }
    public void setCategory(String category) { this.category = category; }
    public String getSpecs() { return specs; }
    public void setSpecs(String specs) { this.specs = specs; }
    public String getImageUrl() { return imageUrl; }
    public void setImageUrl(String imageUrl) { this.imageUrl = imageUrl; }
    public String getDetailUrl() { return detailUrl; }
    public void setDetailUrl(String detailUrl) { this.detailUrl = detailUrl; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
}
