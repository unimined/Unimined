package com.example.union;

import net.fabricmc.api.ModInitializer;
import org.apache.logging.log4j.LogManager;

public class Fabric1201Init implements ModInitializer {
    @Override
    public void onInitialize() {
        LogManager.getLogger("unionmod").info(
            "[unionmod] era=fabric1201 shared={} optional={}",
            Shared.ping(), OptionalModule.ping()
        );
    }
}
