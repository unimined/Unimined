package com.example.union;

/** The sibling-compose-edge content — compiled independently of every
 *  era (compile-independent binary slice), composed into both eras with
 *  compile+runtime flags. Eras reference it directly at compile time
 *  and must find it at runtime. */
public class OptionalModule {
    public static String ping() {
        return "optional-ok";
    }
}
