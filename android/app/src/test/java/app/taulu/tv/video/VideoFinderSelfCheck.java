package app.taulu.tv.video;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public final class VideoFinderSelfCheck {
    private static int fails = 0;

    private static void check(boolean ok, String msg) {
        System.out.println((ok ? "PASS " : "FAIL ") + msg);
        if (!ok) fails++;
    }

    private static VideoFinder.Candidate c(String id, String title, String ch, int len) {
        return new VideoFinder.Candidate(id, title, ch, len, 0);
    }

    private static void unit() {
        check("UZI".equals(VideoFinder.firstArtist("UZI \u2022 Video Mevcut")), "firstArtist bullet");
        check("Sezen Aksu".equals(VideoFinder.firstArtist("Sezen Aksu, Tarkan")), "firstArtist comma");
        check("Ezhel".equals(VideoFinder.firstArtist("Ezhel & Murda")), "firstArtist &");
        check("Drake".equals(VideoFinder.firstArtist("Drake feat. Rihanna")), "firstArtist feat");
        check("yasiyoken anla".equals(VideoFinder.norm("Ya\u015f\u0131yoken Anla!")), "norm turkish");
        check("istanbul".equals(VideoFinder.norm("\u0130stanbul")), "norm dotted I");

        List<VideoFinder.Candidate> raw = Arrays.asList(
                c("lyr", "UZI - Ya\u015f\u0131yoken Anla (Lyrics / S\u00f6zleri)", "Lyric Channel", 198),
                c("slow", "Ya\u015f\u0131yoken Anla slowed reverb", "UZI", 250),
                c("cov", "Ya\u015f\u0131yoken Anla UZI cover", "Someone", 197),
                c("live", "UZI Ya\u015f\u0131yoken Anla canl\u0131 performans", "UZI", 200),
                c("aud", "UZI - Ya\u015f\u0131yoken Anla (Official Audio)", "UZI", 197),
                c("good", "UZI - Ya\u015f\u0131yoken Anla (Official Video)", "UZI", 198),
                c("wrongch", "Ya\u015f\u0131yoken Anla klip", "RandomUploads", 198),
                c("long", "UZI - Ya\u015f\u0131yoken Anla (Official Video)", "UZI", 900));
        List<VideoFinder.Candidate> r = VideoFinder.rank("Ya\u015f\u0131yoken Anla",
                "UZI \u2022 Video Mevcut", 197305, raw);
        System.out.println("  unit ranked: " + r);
        check(!r.isEmpty() && r.get(0).id.equals("good"), "unit: good first");
        for (VideoFinder.Candidate x : r) {
            check(!(x.id.equals("lyr") || x.id.equals("slow") || x.id.equals("cov")
                    || x.id.equals("live") || x.id.equals("aud")), "unit: rejected excluded " + x.id);
        }
        check(r.size() <= 5, "unit: max 5");

        // word allowed when it is part of the track title
        List<VideoFinder.Candidate> r2 = VideoFinder.rank("Live Forever", "Oasis", 280000,
                Arrays.asList(c("lf", "Oasis - Live Forever (Official Video)", "Oasis", 281)));
        check(r2.size() == 1, "unit: 'live' allowed in track title");

        // channel+length without title hit
        List<VideoFinder.Candidate> r3 = VideoFinder.rank("Foo", "Murda", 167000,
                Arrays.asList(c("a", "Murda - Bar", "Murda", 168), c("b", "Murda - Bar", "Murda", 400)));
        check(r3.size() == 1 && r3.get(0).id.equals("a"), "unit: channel+length rule");

        // title hit but wrong channel and wrong length -> 40-40 rejected
        List<VideoFinder.Candidate> r4 = VideoFinder.rank("Foo", "Murda", 167000,
                Arrays.asList(c("c", "Foo", "Random", 500)));
        check(r4.isEmpty(), "unit: low score rejected");

        List<VideoFinder.Candidate> many = new ArrayList<VideoFinder.Candidate>();
        for (int i = 0; i < 9; i++) many.add(c("m" + i, "Murda - Foo (Official Video)", "Murda", 167));
        check(VideoFinder.rank("Foo", "Murda", 167000, many).size() == 5, "unit: cap 5");
        check(VideoFinder.parseLength("1:02:03") == 3723 && VideoFinder.parseLength("3:18") == 198, "unit: parseLength");
    }

    private static List<VideoFinder.Candidate> net(String title, String artist, long dur) throws Exception {
        List<VideoFinder.Candidate> r = VideoFinder.find(title, artist, dur);
        System.out.println("== " + title + " / " + artist + " / " + dur);
        for (VideoFinder.Candidate x : r) System.out.println("   " + x);
        return r;
    }

    public static void main(String[] args) throws Exception {
        unit();
        List<VideoFinder.Candidate> r = net("Ya\u015f\u0131yoken Anla", "UZI \u2022 Video Mevcut", 197305);
        check(!r.isEmpty() && r.get(0).id.equals("5u1_Jp1LCnQ"), "net: UZI -> 5u1_Jp1LCnQ");

        r = net("kozzy", "Murda", 167000);
        check(!r.isEmpty() && r.get(0).channel.toLowerCase().contains("murda")
                && !r.get(0).title.toLowerCase().contains("remix"), "net: kozzy -> Murda channel, not remix");

        r = net("Makina", "Emir", 204000);
        if (!r.isEmpty()) {
            String t = r.get(0).title.toLowerCase();
            check(!(t.contains("lyric") || t.contains("cover") || t.contains("s\u00f6zleri")), "net: Makina not lyrics/cover");
        } else {
            System.out.println("   (no acceptable candidate for Makina)");
        }
        long t0 = System.currentTimeMillis();
        net("kozzy", "Murda", 167000);
        check(System.currentTimeMillis() - t0 < 50, "cache hit is instant");

        System.out.println(fails == 0 ? "ALL OK" : fails + " FAILED");
        if (fails > 0) System.exit(1);
    }
}
