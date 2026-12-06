package sim;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.PacketEventsAPI;
import com.github.retrooper.packetevents.settings.PacketEventsSettings;
public final class PeStub {
  public static void install() {
    PacketEventsSettings settings = new PacketEventsSettings();
    PacketEvents.setAPI(new PacketEventsAPI<Object>() {
      public void load() {} public boolean isLoaded() {return true;} public void init() {} public boolean isInitialized() {return true;}
      public void terminate() {} public boolean isTerminated() {return false;} public Object getPlugin() {return null;}
      public com.github.retrooper.packetevents.manager.server.ServerManager getServerManager() {return () -> com.github.retrooper.packetevents.manager.server.ServerVersion.V_1_21_11;}
      public com.github.retrooper.packetevents.manager.protocol.ProtocolManager getProtocolManager() {return null;}
      public com.github.retrooper.packetevents.manager.player.PlayerManager getPlayerManager() {return null;}
      public com.github.retrooper.packetevents.netty.NettyManager getNettyManager() {return null;}
      public com.github.retrooper.packetevents.injector.ChannelInjector getInjector() {return null;}
      public PacketEventsSettings getSettings() {return settings;}
    });
  }
}
