package com.hiox.rag.faq;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 四份 FAQ 文档格式的解析器测试（合成样例，覆盖各自格式特征）。 */
class FaqParsersTest {

    @Test
    void rtk_colonSameLine() {
        String text = """
                一、 账号、授权与网络问题 (1-45)
                注册码过期了怎么办：重新申请注册码并激活即可恢复使用。
                手簿无法连接接收机：检查蓝牙配对后重新连接。

                二、 数据问题
                静态数据如何导出：在手簿中导出成 RINEX 格式。
                """;
        List<FaqEntry> entries = FaqParsers.parseRtk(text);

        assertEquals(3, entries.size());
        assertEquals("注册码过期了怎么办", entries.get(0).getQuestion());
        assertEquals("重新申请注册码并激活即可恢复使用。", entries.get(0).getAnswer());
        assertEquals("账号、授权与网络问题 (1-45)", entries.get(0).getCategory());
        assertEquals("RTK", entries.get(0).getProductLine());
        assertEquals("数据问题", entries.get(2).getCategory());
    }

    @Test
    void marine_questionThenAnswer() {
        String text = """
                1. 使用前准备
                推进器有打铁声怎么办？ 答：检查螺旋桨是否缠绕异物，必要时更换轴承。
                设备进水了如何处理？ 答：立即断电并联系售后检测。
                """;
        List<FaqEntry> entries = FaqParsers.parseMarine(text);

        assertEquals(2, entries.size());
        assertEquals("推进器有打铁声怎么办？", entries.get(0).getQuestion());
        assertEquals("检查螺旋桨是否缠绕异物，必要时更换轴承。", entries.get(0).getAnswer());
        assertEquals("MARINE", entries.get(0).getProductLine());
    }

    @Test
    void threeD_crossLineQuestionAnswer() {
        String text = """
                1. 常见操作
                三维扫描仪无法开机：
                先检查电池是否有电，再尝试更换充电器。
                若仍无法开机请联系售后。
                扫描数据出现空洞：
                检查标定是否正确后重新扫描。
                """;
        List<FaqEntry> entries = FaqParsers.parseThreeD(text);

        assertEquals(2, entries.size());
        assertEquals("三维扫描仪无法开机：", entries.get(0).getQuestion());
        assertEquals("先检查电池是否有电，再尝试更换充电器。 若仍无法开机请联系售后。",
                entries.get(0).getAnswer());
        assertEquals("扫描数据出现空洞：", entries.get(1).getQuestion());
        assertEquals("THREE_D", entries.get(1).getProductLine());
    }

    @Test
    void totalStation_problemSolutionMarkers() {
        String text = """
                一、 常见硬件问题
                问题表现：全站仪屏幕不亮
                解决方案：检查电池仓触点并充电后重试。
                问题表现：角度读数跳变
                解决方案：重新进行度盘标定。
                """;
        List<FaqEntry> entries = FaqParsers.parseTotalStation(text);

        assertEquals(2, entries.size());
        assertEquals("全站仪屏幕不亮", entries.get(0).getQuestion());
        assertEquals("检查电池仓触点并充电后重试。", entries.get(0).getAnswer());
        assertEquals("TOTAL_STATION", entries.get(0).getProductLine());
        assertEquals("角度读数跳变", entries.get(1).getQuestion());
    }

    @Test
    void dispatchByFilename_andDedup() {
        assertTrue(FaqParsers.parse("RTK常见问题与解决方法.docx", "注册码过期了怎么办：重新激活。")
                .get(0).getProductLine().equals("RTK"));

        var entries = new java.util.ArrayList<>(FaqParsers.parseMarine(
                "设备进水了如何处理？ 答：立即断电。\n设备进水了如何处理？ 答：再次回答。"));
        FaqParsers.dedup(entries);
        assertEquals(1, entries.size(), "同问题去重");
    }
}