package com.dilbodius.backseatr;

import com.dilbodius.backseatr.BackseatrPlugin;

import net.runelite.client.RuneLite;
import net.runelite.client.externalplugins.ExternalPluginManager;

public class BackseatrPluginTest {
    public static void main(String[] args) throws Exception
    {
        ExternalPluginManager.loadBuiltin(BackseatrPlugin.class);
        RuneLite.main(args);
    }
}
