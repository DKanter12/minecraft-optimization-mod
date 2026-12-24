package com.example.client;

import com.example.config.ModConfig;
import net.fabricmc.api.ClientModInitializer;

/**
 * Клиентская часть MC2 Optimizer: грузит общий конфиг
 * (entity culling и кап частиц настраиваются там же — секция "client").
 */
public class MC2OptimizerClient implements ClientModInitializer {
	@Override
	public void onInitializeClient() {
		ModConfig.load();
	}
}
