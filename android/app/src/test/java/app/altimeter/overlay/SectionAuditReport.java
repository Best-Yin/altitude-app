package app.altimeter.overlay;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Locale;

/** Writes build/section-audit.md: every section-enforcement record and what the app can and cannot read from it. */
public class SectionAuditReport {
    @Test
    public void write() throws Exception {
        CameraDb db = new CameraDb();
        db.parse(Files.readAllBytes(Paths.get("../../cameras.json")));
        StringBuilder ok = new StringBuilder(), doubt = new StringBuilder();
        int n = 0, good = 0;
        for (CameraDb.Camera c : db.all()) {
            if (!c.section) continue;
            n++;
            String why;
            if (c.zones.length == 0) why = "地址沒有里程，長度不明";
            else if (c.zones.length > 1) {
                CameraDb.Zone z = c.zoneFor(Float.NaN);
                why = "一筆資料含 " + c.zones.length + " 段" + (z == null ? "，長度不同且無法判斷適用哪一段" : "，長度相近");
            } else if (c.both) why = "雙向共用一個座標點，無法確認是哪個方向的起點";
            else if (c.heading < 0) why = "方向未標示，無法確認座標點是起點還是終點";
            else why = null;
            StringBuilder len = new StringBuilder();
            for (CameraDb.Zone z : c.zones) len.append(len.length() > 0 ? " / " : "").append(String.format(Locale.US, "%.2f km", z.length / 1000));
            String row = String.format(Locale.US, "| %d | %s | %d | %s | %s | %.5f, %.5f | %s |\n", n, c.address, c.limit,
                    len.length() == 0 ? "不明" : len, c.both ? "雙向" : c.heading < 0 ? "未知" : c.heading + "°", c.lat, c.lon, why == null ? "" : why);
            if (why == null) {
                good++;
                ok.append(row);
            } else {
                doubt.append(row);
            }
        }
        String head = "| # | 地址 | 速限 | 長度 | 方向 | 座標 | 無法確認的原因 |\n|---|---|---|---|---|---|---|\n";
        String md = "# 區間測速資料檢查\n\n資料日期 " + db.updated + "，共 " + n + " 筆區間測速。\n\n"
                + "政府資料每筆只有一個座標點，沒有終點座標；長度由地址裡的里程讀出。\n"
                + "App 以通過該座標點為起點，行駛滿讀出的長度後結束。\n\n"
                + "## 可直接使用（" + good + " 筆）\n\n長度與方向都能從資料讀出。\n\n" + head + ok
                + "\n## 無法確認（" + (n - good) + " 筆）\n\n這些路段 App 仍會提醒，但起點、終點或長度需要實地或圖資確認。\n\n" + head + doubt;
        Files.createDirectories(Paths.get("build"));
        Files.write(Paths.get("build/section-audit.md"), md.getBytes(StandardCharsets.UTF_8));
    }
}
