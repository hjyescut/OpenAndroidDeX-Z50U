package com.ccrstech.openandroiddex.launcher;

import android.icu.util.ChineseCalendar;

import java.util.Date;

/**
 * v20.20: 中国农历 conversion for the taskbar calendar, on top of the platform's own ICU
 * ChineseCalendar (android.icu.util, API 24+) — no bundled tables and no third-party code.
 *
 * <p>Fields verified on the Z50U (MyOS 13, Android 13): MONTH is 0-based (0 = 正月),
 * IS_LEAP_MONTH is 1 for a leap month, DAY_OF_MONTH is 1..30, and YEAR is the position in
 * the 60-year sexagenary cycle (2026-02-17 正月初一 → YEAR=43, i.e. 丙午). 2025-07-25 →
 * MONTH=5 leap=1 (闰六月), 2020-05-23 → 闰四月, 2023-03-22 → 闰二月.
 */
final class LunarDate {
    private static final String[] MONTHS = {
            "正月", "二月", "三月", "四月", "五月", "六月",
            "七月", "八月", "九月", "十月", "冬月", "腊月"
    };
    private static final String[] DAYS = {
            "初一", "初二", "初三", "初四", "初五", "初六", "初七", "初八", "初九", "初十",
            "十一", "十二", "十三", "十四", "十五", "十六", "十七", "十八", "十九", "二十",
            "廿一", "廿二", "廿三", "廿四", "廿五", "廿六", "廿七", "廿八", "廿九", "三十"
    };
    private static final String[] STEMS = {"甲", "乙", "丙", "丁", "戊", "己", "庚", "辛", "壬", "癸"};
    private static final String[] BRANCHES = {"子", "丑", "寅", "卯", "辰", "巳", "午", "未", "申", "酉", "戌", "亥"};
    private static final String[] ZODIAC = {"鼠", "牛", "虎", "兔", "龙", "蛇", "马", "羊", "猴", "鸡", "狗", "猪"};

    /** Position in the 60-year sexagenary cycle (1..60). */
    final int cycleYear;
    /** 0-based lunar month (0 = 正月 .. 11 = 腊月). */
    final int month;
    /** 1..30. */
    final int day;
    final boolean leap;

    private LunarDate(int cycleYear, int month, int day, boolean leap) {
        this.cycleYear = cycleYear;
        this.month = month;
        this.day = day;
        this.leap = leap;
    }

    static LunarDate of(Date when) {
        try {
            ChineseCalendar c = new ChineseCalendar();
            c.setTime(when);
            int cy = c.get(ChineseCalendar.YEAR);
            int m = c.get(ChineseCalendar.MONTH);
            int d = c.get(ChineseCalendar.DAY_OF_MONTH);
            boolean lp = c.get(ChineseCalendar.IS_LEAP_MONTH) == 1;
            if (cy < 1 || m < 0 || m >= MONTHS.length || d < 1 || d > DAYS.length) return null;
            return new LunarDate(cy, m, d, lp);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 正月 / 二月 / 闰六月 / 冬月 / 腊月. */
    String monthName() {
        return (leap ? "闰" : "") + MONTHS[month];
    }

    /** 初一 .. 三十. */
    String dayName() {
        return DAYS[Math.max(0, Math.min(DAYS.length - 1, day - 1))];
    }

    /** 甲乙丙丁… for the lunar year (e.g. 丙午). */
    String yearGanzhi() {
        int i = cycleYear - 1;
        return STEMS[((i % 10) + 10) % 10] + BRANCHES[((i % 12) + 12) % 12];
    }

    String zodiac() {
        return ZODIAC[(((cycleYear - 1) % 12) + 12) % 12];
    }

    /** 丙午年冬月廿四. */
    String full() {
        return yearGanzhi() + "年" + monthName() + dayName();
    }

    /**
     * Label under a Gregorian day cell: 初一 shows the lunar month name (冬月 / 闰六月), the
     * rest show the lunar day (初二 … 三十) — what a Chinese calendar's month grid does.
     */
    String cellLabel() {
        return day == 1 ? monthName() : dayName();
    }
}
