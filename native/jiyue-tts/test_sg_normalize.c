/* Host tests. Compile alongside sg_normalize.c with the generated headers. */
#include <assert.h>
#include <string.h>
#include "sg_internal.h"

static void check(const char *input, const char *expected) {
    char out[512];
    int bytes = (int)strlen(expected);
    assert(bytes + 2 <= (int)sizeof(out));
    memset(out, '#', sizeof(out));
    assert(sg_normalize(input, out, bytes + 1) == bytes);
    assert(!strcmp(out, expected));
    assert(out[bytes + 1] == '#');
    memset(out, '#', sizeof(out));
    assert(sg_normalize(input, out, bytes) == -1);
    assert(out[bytes] == '#');
    if (bytes) assert(!out[0]);
}

int main(void) {
    char small[4];
    assert(sg_normalize(NULL, small, sizeof(small)) == -1);
    assert(sg_normalize("1", NULL, 1) == -1);
    check("", "");
    check("Hello, AI！", "Hello, AI！");
    check("第10章，共101次。", "第十章，共一百零一次。");
    check("0, 11, 1010, 110000, 100000001", "零, 十一, 一千零一十, 十一万, 一亿零一");
    check("1,000,000和3.14159。", "一百万和三点一四一五九。");
    check("007，０９，13012345566", "零零七，零九，一三零一二三四五五六六");
    check("2026年01月02日", "二零二六年一月二日");
    check("2024-02-29，2026/12/15", "二零二四年二月二十九日，二零二六年十二月十五日");
    check("2026.1.7日", "二零二六年一月七日");
    check("早上08:05，下午２：３０", "早上八点零五分，下午两点三十分");
    check("00:00、12:30:00、24:00", "零点、十二点三十分、二十四点");
    check("9∶00∶03、23:59:07", "九点过三秒、二十三点五十九分零七秒");
    check("提醒：8:00 AM，02:15pm", "提醒：上午八点整，下午两点十五分");
    check("3:2、12:60、25:12:33、24:01", "三:二、十二:六十、二十五:十二:三十三、二十四:零一");
    check("1:22:33:44、12:30:9", "一:二十二:三十三:四十四、十二:三十:九");
    check("￥1,234.50、¥123.05、12.00元", "一千二百三十四元五角、一百二十三元零五分、十二元");
    char price[128];
    assert(sg_normalize_durian("12.50元、￥12.50", price, sizeof(price)) > 0);
    assert(!strcmp(price, "十二点五零元、人民币十二点五元"));
    check("￥0.05，￥1.5万，零售人民币99元", "五分，一点五万元，零售人民币九十九元");
    check("-5.1% 和 ８０％", "负百分之五点一 和 百分之八十");
    return 0;
}
