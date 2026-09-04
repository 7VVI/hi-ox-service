package com.hiox.rag.faq;

import java.util.ArrayList;
import java.util.List;

/**
 * FAQ 问答对：摄取管线的结构化产物单元，落 Milvus faq_knowledge 集合。
 */
public class FaqEntry {

    private String question;
    private String answer;
    private String productLine;   // RTK / MARINE / THREE_D / TOTAL_STATION
    private String category = ""; // 所属大类标题
    private List<String> models = new ArrayList<>();
    private List<String> errorCodes = new ArrayList<>();
    private List<String> keywords = new ArrayList<>();
    private String problemType = "OPERATE";
    private String source = "";   // 来源文档名（溯源 + 幂等重灌）

    public FaqEntry(String question, String answer, String productLine, String category) {
        this.question = question;
        this.answer = answer;
        this.productLine = productLine;
        this.category = category;
    }

    public String getQuestion() { return question; }
    public void setQuestion(String question) { this.question = question; }
    public String getAnswer() { return answer; }
    public void setAnswer(String answer) { this.answer = answer; }
    public String getProductLine() { return productLine; }
    public void setProductLine(String productLine) { this.productLine = productLine; }
    public String getCategory() { return category; }
    public void setCategory(String category) { this.category = category; }
    public List<String> getModels() { return models; }
    public void setModels(List<String> models) { this.models = models; }
    public List<String> getErrorCodes() { return errorCodes; }
    public void setErrorCodes(List<String> errorCodes) { this.errorCodes = errorCodes; }
    public List<String> getKeywords() { return keywords; }
    public void setKeywords(List<String> keywords) { this.keywords = keywords; }
    public String getProblemType() { return problemType; }
    public void setProblemType(String problemType) { this.problemType = problemType; }
    public String getSource() { return source; }
    public void setSource(String source) { this.source = source; }
}