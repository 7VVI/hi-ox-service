package com.hiox.storage.mysql.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

/** support_doc 行实体（白名单卡片数据源）。 */
@TableName("catalog_support_doc")
public class SupportDocEntity {

    @TableId
    private String docId;
    private String productSku;
    private String title;
    private String docType;
    private String version;
    private String format;
    private String sizeLabel;
    private String ossKey;
    private String downloadUrl;
    private String status;

    public String getDocId() { return docId; }
    public void setDocId(String docId) { this.docId = docId; }
    public String getProductSku() { return productSku; }
    public void setProductSku(String productSku) { this.productSku = productSku; }
    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }
    public String getDocType() { return docType; }
    public void setDocType(String docType) { this.docType = docType; }
    public String getVersion() { return version; }
    public void setVersion(String version) { this.version = version; }
    public String getFormat() { return format; }
    public void setFormat(String format) { this.format = format; }
    public String getSizeLabel() { return sizeLabel; }
    public void setSizeLabel(String sizeLabel) { this.sizeLabel = sizeLabel; }
    public String getOssKey() { return ossKey; }
    public void setOssKey(String ossKey) { this.ossKey = ossKey; }
    public String getDownloadUrl() { return downloadUrl; }
    public void setDownloadUrl(String downloadUrl) { this.downloadUrl = downloadUrl; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
}
