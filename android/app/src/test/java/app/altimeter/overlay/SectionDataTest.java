package app.altimeter.overlay;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/** How section-enforcement addresses are read. */
public class SectionDataTest {

    private static void zone(String address, double... lengths) {
        CameraDb.Zone[] z = CameraDb.zonesOf(address);
        assertEquals(address, lengths.length, z.length);
        for (int i = 0; i < lengths.length; i++) assertEquals(address, lengths[i], z[i].length, 0.5);
    }

    @Test
    public void kilometrePostsInEveryStyleTheDataUses() {
        zone("屏東縣台26線尖山段8.5-13.7K", 5200);
        zone("宜蘭縣台9線137K+295m至141K+458m(谷風隧道)", 4163);
        zone("宜蘭縣台9線129k+404m至136k+883m(觀音隧道)", 7479);
        zone("宜蘭縣南澳鄉台9線110k+960m至蘇澳鎮台9線108k+224m(東澳隧道)", 2736);
        zone("新北市台65線快速公路北向7.9K主線至4.5K", 3400);
        zone("新北市台64線快速公路東向21.4K主線至23.2K", 1800);
        zone("臺東縣臺11線129.61至126.13K(小馬)", 3480);
        zone("臺東縣臺11線126.13K至129.61(小馬)");
        zone("彰化縣鹿港鎮台61線177至168.1公里(快速道路)(20公噸以上大貨車速限80公里/小時)", 8900);
        zone("新北市新莊區壽山路（北118線0K至1.2K）（往新莊方向）", 1200);
        zone("新北市台9線33.3K至37.2K（雙向）", 3900);
    }

    @Test
    public void addressesWithoutKilometrePostsStateNoLength() {
        zone("高雄市松藝路段");
        zone("花蓮縣蘇花改仁水隧道");
        zone("桃園市萬壽路一段(東萬壽路309巷-萬壽路一段1275巷)");
        zone("新北市環河路（中央路至白馬寺，雙向）");
        zone("臺中市龍井區向上路6段與中興路口至沙鹿區向上路6段與自立路口");
    }

    @Test
    public void recordsHoldingTwoStretches() {
        zone("苗栗縣縣道140線16.2公里至16.9公里及23.1公里至25.1公里", 700, 2000);
        zone("苗栗縣台3線103.2公里至108公里及台3線114.3公里至123.6公里", 4800, 9300);
        zone("南投縣臺21線53.8K至51.1K(北向)/臺21線51.1K至53.9K(南向)", 2700, 2800);
        CameraDb.Zone[] z = CameraDb.zonesOf("南投縣臺21線53.8K至51.1K(北向)/臺21線51.1K至53.9K(南向)");
        assertEquals(0, z[0].heading);
        assertEquals(180, z[1].heading);
    }

    @Test
    public void theStretchForOurDirectionIsChosenOnlyWhenTheRecordSettlesIt() {
        CameraDb db = Sim.db(
                Sim.cam(Sim.at(0, 0), 60, -1, "南投縣臺21線53.8K至51.1K(北向)/臺21線51.1K至53.9K(南向)", true),
                Sim.cam(Sim.at(0, 0), 60, -1, "苗栗縣縣道140線16.2公里至16.9公里及23.1公里至25.1公里", true),
                Sim.cam(Sim.at(0, 0), 50, -1, "臺南市市道182線27.2248公里至28.358公里處(往高雄)；市道182線28.3378公里至27.1907公里處(往關廟)", true));
        assertEquals(2800, db.all()[0].zoneFor(170f).length, 0.5);
        assertEquals(2700, db.all()[0].zoneFor(10f).length, 0.5);
        assertNull("two different lengths, no direction given: unknown", db.all()[1].zoneFor(0f));
        assertNotNull("both stretches are the same road and length", db.all()[2].zoneFor(0f));
        assertEquals("a record with two stretches has no single length", 0, db.all()[1].sectionLen, 0);
    }

    @Test
    public void bothWaysIsNotTheSameAsDirectionUnknown() {
        CameraDb db = Sim.db(
                Sim.cam(Sim.at(0, 0), 40, -1, "新北市台9線33.3K至37.2K（雙向）", true),
                Sim.cam(Sim.at(0, 0), 70, -1, "屏東縣台1線戰備道429.5-433K", true),
                Sim.cam(Sim.at(0, 0), 60, -1, "金門縣金門大橋0.4K至5.1K(東向)", true));
        assertEquals(true, db.all()[0].both);
        assertEquals(-1, db.all()[0].heading);
        assertEquals(false, db.all()[1].both);
        assertEquals(-1, db.all()[1].heading);
        assertEquals(90, db.all()[2].heading);
    }
}
