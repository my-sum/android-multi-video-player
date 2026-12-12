package com.local.multivideo.sniffer;

import java.util.List;

final class RefreshMatch {
    private RefreshMatch() {}

    static int unique(String original, List<String> fingerprints) {
        if (original == null || original.isBlank()) return -1;
        int match = -1;
        for (int i = 0; i < fingerprints.size(); i++) {
            if (original.equals(fingerprints.get(i))) {
                if (match >= 0) return -1;
                match = i;
            }
        }
        return match;
    }
}
