package com.eventlens.simulation;

import java.util.ArrayList;
import java.util.List;

/** Seeds given in an environment variable: "1-5", "1,3,7" or "4". */
public final class SeedSpec {
    private SeedSpec() {
    }

    public static List<Long> parse(String spec) {
        List<Long> seeds = new ArrayList<>();
        for (String part : spec.split(",")) {
            String s = part.trim();
            if (s.isEmpty()) {
                continue;
            }
            int dash = s.indexOf('-', 1);
            if (dash > 0) {
                long from = Long.parseLong(s.substring(0, dash).trim());
                long to = Long.parseLong(s.substring(dash + 1).trim());
                for (long v = from; v <= to; v++) {
                    seeds.add(v);
                }
            } else {
                seeds.add(Long.parseLong(s));
            }
        }
        return seeds;
    }
}
