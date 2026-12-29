package com.thermalhunter.core;

import com.thermalhunter.root.T;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.StringReader;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class DrainStatsTest {

    @Test
    public void parseUidTokenHandlesSystemAppCloneAndIsolated() {
        assertEquals(0, DrainStats.parseUidToken("0"));
        assertEquals(1000, DrainStats.parseUidToken("1000"));
        assertEquals(10322, DrainStats.parseUidToken("u0a322"));
        assertEquals(99910322, DrainStats.parseUidToken("u999a322"));
        assertEquals(1001000, DrainStats.parseUidToken("u10s1000"));
        assertEquals(99012, DrainStats.parseUidToken("u0i12"));
        assertEquals(90005, DrainStats.parseUidToken("u0ai5"));
        assertEquals(-1, DrainStats.parseUidToken("invalid"));
    }

    @Test
    public void mergeEstimatedPowerRecoversPerAppMahWhenVendorWifiExplodes() throws Exception {
        String checkin = ""
                + "9,0,i,uid,10322,com.tencent.mm\n"
                + "9,0,i,uid,10546,com.ss.android.ugc.aweme\n"
                + "9,0,l,bt,0,78613150,38662766,0,0,1798449312935,50332339,10381960,7278\n"
                + "9,0,l,dc,113,113,99,14,9149,1242,0,0\n"
                + "9,0,l,pws,7278,8144,8144,8144\n"
                + "9,0,l,pwi,scrn,871,1,0,0\n"
                + "9,0,l,pwi,cpu,2607,0,0,0\n"
                + "9,0,l,pwi,wifi,1965877292,0,0,0\n"
                + "9,0,l,pwi,???,22.9,0,0,0\n"
                + "9,10322,l,pwi,uid,69325783,1,141,0\n"
                + "9,10322,l,cpu,2000000,2000000,0\n"
                + "9,10322,l,st,3873416,135923,0,75162716,0,0,9879\n"
                + "9,99910322,l,pwi,uid,250841537,1,0,0\n"
                + "9,99910322,l,cpu,500000,250000,0\n"
                + "9,10546,l,pwi,uid,303109808,1,246,0\n"
                + "9,10546,l,cpu,3000000,2400000,0\n"
                + "9,10546,l,st,6734093,1502525,0,13441474,0,0,39977881\n";

        JSONObject rep = DrainStats.parse(new BufferedReader(new StringReader(checkin)));
        assertTrue(rep.optBoolean("ok"));
        // Initial checkin parse rejects poisoned uid power
        assertFalse(rep.optBoolean("appPowerAvailable"));

        // Verify clone UID 99910322 inherited com.tencent.mm package name
        JSONArray appsBefore = rep.getJSONArray("apps");
        boolean foundClone = false;
        for (int i = 0; i < appsBefore.length(); i++) {
            JSONObject a = appsBefore.getJSONObject(i);
            if (a.optInt("uid") == 99910322) {
                foundClone = true;
                assertEquals("com.tencent.mm", a.getJSONArray("pkgs").getString(0));
            }
        }
        assertTrue("Expected clone uid 99910322 in apps", foundClone);

        // Verify "???" mapped cleanly to comp_other before fallback
        JSONArray compsBefore = rep.getJSONArray("components");
        boolean hasUnknownLiteral = false;
        for (int i = 0; i < compsBefore.length(); i++) {
            if ("???".equals(compsBefore.getJSONObject(i).optString("name"))) hasUnknownLiteral = true;
        }
        assertFalse("Raw ??? should be mapped to comp_other", hasUnknownLiteral);

        // Now run fallback text parser on real Android 16 Estimated power use format
        String textDump = ""
                + "Battery History:\n"
                + "  Estimated power use (mAh):\n"
                + "    Capacity: 7278, Computed drain: 8194, actual drain: 8194\n"
                + "    Global\n"
                + "    screen: 871 apps: 871\n"
                + "    cpu: 2607 apps: 2607\n"
                + "    audio: 69.6 apps: 69.6 duration: 2h 10m\n"
                + "    wifi: 1965877292 apps: 1965877297\n"
                + "    wakelock: 22.9 apps: 22.9 duration: 2h 38m\n"
                + "      (on battery, screen on)\n"
                + "      screen: 870 apps: 870\n"
                + "  UID u0a546: 303109808 fg: 205029056 (1h 52m)\n"
                + "      screen=246 cpu=131 (1h 30m) cpu:fg=124 (22m) audio=54.0 (1h 41m) audio:fg=44.9 sensors=0.414 gnss=1.03 wifi=303109375 wifi:fg=205027891 wakelock=0.118\n"
                + "      (on battery, screen on) screen=246 cpu=130 wifi=205027891\n"
                + "  UID u0a322: 69321149 fg: 9975079\n"
                + "      screen=141 cpu=160 (20m) cpu:fg=101 audio=2.56 wifi=69321830 wakelock=4.16\n"
                + "  UID u999a322: 250850852 bg: 250850330\n"
                + "      cpu=18.5 wifi=250850833 wakelock=1.2\n"
                + "  All partial wake locks:\n"
                + "  Wake lock u0a322 ...\n";

        boolean merged = DrainStats.mergeEstimatedPower(rep, new BufferedReader(new StringReader(textDump)));
        assertTrue(merged);
        assertTrue(rep.optBoolean("appPowerAvailable"));

        JSONArray excluded = rep.getJSONArray("excludedPowerComponents");
        assertEquals(1, excluded.length());
        assertEquals(T.k("comp_wifi"), excluded.getString(0));

        // Apps sorted by recovered mAh descending: u0a546 (~432.6), u0a322 (~307.7), u999a322 (~19.7)
        JSONArray apps = rep.getJSONArray("apps");
        assertEquals(10546, apps.getJSONObject(0).getInt("uid"));
        assertEquals(432.6, apps.getJSONObject(0).getDouble("mah"), 0.2);
        assertEquals(246.0, apps.getJSONObject(0).getDouble("screenMah"), 0.1);

        assertEquals(10322, apps.getJSONObject(1).getInt("uid"));
        assertEquals(307.7, apps.getJSONObject(1).getDouble("mah"), 0.2);

        assertEquals(99910322, apps.getJSONObject(2).getInt("uid"));
        assertEquals(19.7, apps.getJSONObject(2).getDouble("mah"), 0.2);

        // Components should now include comp_wakelock and exclude wifi
        JSONArray comps = rep.getJSONArray("components");
        boolean foundWakelock = false, foundWifi = false;
        for (int i = 0; i < comps.length(); i++) {
            String n = comps.getJSONObject(i).getString("name");
            if (T.k("comp_wakelock").equals(n)) foundWakelock = true;
            if (T.k("comp_wifi").equals(n)) foundWifi = true;
        }
        assertTrue("Expected wakelock component from Global", foundWakelock);
        assertFalse("Corrupt wifi component must be excluded", foundWifi);
    }
}
