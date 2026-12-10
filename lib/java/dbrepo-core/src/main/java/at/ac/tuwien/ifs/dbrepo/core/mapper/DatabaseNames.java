package at.ac.tuwien.ifs.dbrepo.core.mapper;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

public final class DatabaseNames {
    private static final Pattern NON_WORD = Pattern.compile("[^\\w]");

    private DatabaseNames() {}

    public static String internalName(String name) {
        if (name == null) return null;
        return NON_WORD.matcher(Normalizer.normalize(name, Normalizer.Form.NFD)).replaceAll("_").toLowerCase(Locale.ENGLISH);
    }
}
