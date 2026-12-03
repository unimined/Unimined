package com.example.union;

/** Shared root content — minecraft-independent by discipline. Every era
 *  member compiles against this through membership; at runtime it must
 *  be present exactly once in the union. */
public class Shared {
    public static String ping() {
        return "shared-ok";
    }
}
