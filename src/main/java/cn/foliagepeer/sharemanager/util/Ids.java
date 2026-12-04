package cn.foliagepeer.sharemanager.util;

import java.security.SecureRandom;

public final class Ids {

    private static final String ID_ALPHABET = "abcdefghijklmnopqrstuvwxyz23456789";

    private static final SecureRandom RANDOM = new SecureRandom();

    private Ids() {
    }

    public static String randomId(int length) {
        var sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(ID_ALPHABET.charAt(RANDOM.nextInt(ID_ALPHABET.length())));
        }
        return sb.toString();
    }
}
