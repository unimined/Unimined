package com.example.union;

import net.fabricmc.api.ModInitializer;
import org.apache.logging.log4j.LogManager;

public class Fabric1211Init implements ModInitializer {
    @Override
    public void onInitialize() {
        LogManager.getLogger("unionmod").info(
            "[unionmod] era=fabric1211 shared={} optional={}",
            Shared.ping(), OptionalModule.ping()
        );
    }
}
