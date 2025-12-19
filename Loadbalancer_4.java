package edu.brown.cs.sdn.apps.loadbalancer;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

import org.openflow.protocol.OFMatch;
import org.openflow.protocol.OFMessage;
import org.openflow.protocol.OFPacketIn;
import org.openflow.protocol.OFPort;
import org.openflow.protocol.OFType;
import org.openflow.protocol.action.OFAction;
import org.openflow.protocol.action.OFActionOutput;
import org.openflow.protocol.action.OFActionSetField;
import org.openflow.protocol.instruction.OFInstruction;
import org.openflow.protocol.instruction.OFInstructionApplyActions;
import org.openflow.protocol.instruction.OFInstructionGotoTable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import edu.brown.cs.sdn.apps.util.SwitchCommands;

import net.floodlightcontroller.core.FloodlightContext;
import net.floodlightcontroller.core.IFloodlightProviderService;
import net.floodlightcontroller.core.IOFMessageListener;
import net.floodlightcontroller.core.IOFSwitch.PortChangeType;
import net.floodlightcontroller.core.IOFSwitch;
import net.floodlightcontroller.core.IOFSwitchListener;
import net.floodlightcontroller.core.ImmutablePort;
import net.floodlightcontroller.core.module.FloodlightModuleContext;
import net.floodlightcontroller.core.module.FloodlightModuleException;
import net.floodlightcontroller.core.module.IFloodlightModule;
import net.floodlightcontroller.core.module.IFloodlightService;
import net.floodlightcontroller.devicemanager.IDevice;
import net.floodlightcontroller.devicemanager.IDeviceService;
import net.floodlightcontroller.packet.ARP;
import net.floodlightcontroller.packet.Ethernet;
import net.floodlightcontroller.packet.IPv4;
import net.floodlightcontroller.packet.TCP;
import net.floodlightcontroller.util.MACAddress;

/**
 * Distributed load balancer implementation.
 * 
 * Handles connection distribution across backend servers using round-robin.
 * Rewrites packet headers at switches to make redirection transparent.
 */
public class LoadBalancer implements IFloodlightModule, IOFSwitchListener, IOFMessageListener {
    
    public static final String MODULE_NAME = LoadBalancer.class.getSimpleName();
    
    private IFloodlightProviderService floodlightProv;
    private IDeviceService deviceProv;
    
    public static byte table;
    
    // Timeout for connection-specific rules
    private static final int IDLE_TIMEOUT = 20;
    
    // Rule priorities - connection-specific rules need highest priority
    private static final int CONNECTION_RULE_PRIORITY = 100;
    private static final int VIRTUAL_IP_RULE_PRIORITY = 50;
    
    protected static Logger log;
    
    // Map virtual IP to load balancer instance
    private Map<Integer, LoadBalancerInstance> instances;

    @Override
    public String getName() {
        return MODULE_NAME;
    }

    @Override
    public boolean isCallbackOrderingPrereq(OFType type, String name) {
        return false;
    }

    @Override
    public boolean isCallbackOrderingPostreq(OFType type, String name) {
        // We want to run before the forwarding module
        return (OFType.PACKET_IN == type && "forwarding".equals(name));
    }

    @Override
    public Collection<Class<? extends IFloodlightService>> getModuleServices() {
        return null;
    }

    @Override
    public Map<Class<? extends IFloodlightService>, IFloodlightService> getServiceImpls() {
        return null;
    }

    @Override
    public Collection<Class<? extends IFloodlightService>> getModuleDependencies() {
        Collection<Class<? extends IFloodlightService>> deps = 
            new ArrayList<Class<? extends IFloodlightService>>();
        deps.add(IFloodlightProviderService.class);
        deps.add(IDeviceService.class);
        return deps;
    }

    @Override
    public void init(FloodlightModuleContext context) throws FloodlightModuleException {
        log = LoggerFactory.getLogger(MODULE_NAME);
        
        this.floodlightProv = context.getServiceImpl(IFloodlightProviderService.class);
        this.deviceProv = context.getServiceImpl(IDeviceService.class);
        
        Map<String, String> config = context.getConfigParams(this);
        this.table = Byte.parseByte(config.get("table"));
        
        this.instances = new HashMap<Integer, LoadBalancerInstance>();
        
        log.info("LoadBalancer initialized (table={})", table);
    }

    @Override
    public void startUp(FloodlightModuleContext context) throws FloodlightModuleException {
        this.floodlightProv.addOFSwitchListener(this);
        this.floodlightProv.addOFMessageListener(OFType.PACKET_IN, this);
        log.info("LoadBalancer started");
    }

    /**
     * Get load balancer instance for a virtual IP.
     */
    public LoadBalancerInstance getInstance(int virtualIP) {
        return this.instances.get(virtualIP);
    }

    /**
     * Create a new load balancer instance.
     */
    public LoadBalancerInstance createInstance(int virtualIP, byte[] virtualMAC, int[] hosts) {
        LoadBalancerInstance instance = new LoadBalancerInstance(virtualIP, virtualMAC, hosts);
        this.instances.put(virtualIP, instance);
        log.info("Created LB instance for {}", ipToString(virtualIP));
        return instance;
    }

    // Switch event handlers

    @Override
    public void switchAdded(long switchId) {
        IOFSwitch sw = this.floodlightProv.getSwitch(switchId);
        log.info("Switch s{} added", switchId);
        
        // Install initial rules for all load balancer instances
        for (LoadBalancerInstance inst : this.instances.values()) {
            installInitialRules(sw, inst);
        }
    }

    @Override
    public void switchRemoved(long switchId) {
        // Don't need to do anything
    }

    @Override
    public void switchActivated(long switchId) {
        // Nothing here
    }

    @Override
    public void switchPortChanged(long switchId, ImmutablePort port, PortChangeType type) {
        // Not relevant for us
    }

    @Override
    public void switchChanged(long switchId) {
        // Nope
    }

    /**
     * Handle incoming packets that don't match existing rules.
     */
    @Override
    public Command receive(IOFSwitch sw, OFMessage msg, FloodlightContext cntx) {
        if (msg.getType() != OFType.PACKET_IN) {
            return Command.CONTINUE;
        }
        
        OFPacketIn pktIn = (OFPacketIn) msg;
        Ethernet ethPkt = new Ethernet();
        ethPkt.deserialize(pktIn.getPacketData(), 0, pktIn.getPacketData().length);
        
        // We only care about IP packets
        if (ethPkt.getEtherType() != Ethernet.TYPE_IPv4) {
            return Command.CONTINUE;
        }
        
        IPv4 ipPkt = (IPv4) ethPkt.getPayload();
        int dstIp = ipPkt.getDestinationAddress();
        
        // Is this for one of our virtual IPs?
        LoadBalancerInstance instance = this.instances.get(dstIp);
        if (instance == null) {
            return Command.CONTINUE;  // Not for us
        }
        
        // Handle ARP requests
        if (ethPkt.getEtherType() == Ethernet.TYPE_ARP) {
            ARP arpPkt = (ARP) ethPkt.getPayload();
            if (arpPkt.getOpCode() == ARP.OP_REQUEST) {
                handleArpRequest(sw, pktIn, ethPkt, arpPkt, instance);
                return Command.STOP;
            }
        }
        
        // Handle TCP packets
        if (ipPkt.getProtocol() == IPv4.PROTOCOL_TCP) {
            TCP tcpPkt = (TCP) ipPkt.getPayload();
            
            if ((tcpPkt.getFlags() & TCP.TCP_FLAG_SYN) != 0) {
                // New connection
                handleNewConnection(sw, ethPkt, ipPkt, tcpPkt, instance);
                return Command.STOP;
            } else {
                // TCP packet without matching rule - connection probably timed out
                sendTcpReset(sw, pktIn, ethPkt, ipPkt, tcpPkt);
                return Command.STOP;
            }
        }
        
        return Command.CONTINUE;
    }

    /**
     * Install initial rules when a switch joins.
     * These rules direct packets to the controller for processing.
     */
    private void installInitialRules(IOFSwitch sw, LoadBalancerInstance instance) {
        int vip = instance.getVirtualIP();
        
        log.debug("Installing initial rules on s{} for VIP {}", sw.getId(), ipToString(vip));
        
        // Rule 1: Send TCP packets to controller (we'll check for SYN there)
        OFMatch tcpMatch = new OFMatch();
        tcpMatch.setDataLayerType(OFMatch.ETH_TYPE_IPV4);
        tcpMatch.setNetworkProtocol(OFMatch.IP_PROTO_TCP);
        tcpMatch.setNetworkDestination(vip);
        
        OFInstruction tcpInst = new OFInstructionApplyActions(
            java.util.Collections.singletonList(
                new OFActionOutput(OFPort.OFPP_CONTROLLER)));
        
        SwitchCommands.installRule(sw, table, 
            (short)(VIRTUAL_IP_RULE_PRIORITY + 10),
            tcpMatch, java.util.Collections.singletonList(tcpInst),
            SwitchCommands.NO_TIMEOUT, SwitchCommands.NO_TIMEOUT);
        
        // Rule 2: Send ARP to controller
        OFMatch arpMatch = new OFMatch();
        arpMatch.setDataLayerType(OFMatch.ETH_TYPE_ARP);
        arpMatch.setNetworkDestination(vip);
        
        OFInstruction arpInst = new OFInstructionApplyActions(
            java.util.Collections.singletonList(
                new OFActionOutput(OFPort.OFPP_CONTROLLER)));
        
        SwitchCommands.installRule(sw, table, VIRTUAL_IP_RULE_PRIORITY,
            arpMatch, java.util.Collections.singletonList(arpInst),
            SwitchCommands.NO_TIMEOUT, SwitchCommands.NO_TIMEOUT);
        
        // Rule 3: Send everything else to routing table
        OFMatch defaultMatch = new OFMatch();
        defaultMatch.setDataLayerType(OFMatch.ETH_TYPE_IPV4);
        defaultMatch.setNetworkDestination(vip);
        
        OFInstruction gotoInst = new OFInstructionGotoTable(
            ShortestPathSwitching.table);
        
        SwitchCommands.installRule(sw, table,
            (short)(VIRTUAL_IP_RULE_PRIORITY - 10),
            defaultMatch, java.util.Collections.singletonList(gotoInst),
            SwitchCommands.NO_TIMEOUT, SwitchCommands.NO_TIMEOUT);
    }

    /**
     * Handle ARP requests for virtual IP.
     */
    private void handleArpRequest(IOFSwitch sw, OFPacketIn pktIn, 
                                  Ethernet ethPkt, ARP arpPkt,
                                  LoadBalancerInstance instance) {
        
        log.debug("Got ARP request for VIP {} from {}", 
            ipToString(instance.getVirtualIP()),
            MACAddress.valueOf(ethPkt.getSourceMACAddress()));
        
        // Build ARP reply
        Ethernet arpReply = new Ethernet();
        arpReply.setEtherType(Ethernet.TYPE_ARP);
        arpReply.setSourceMACAddress(instance.getVirtualMAC());
        arpReply.setDestinationMACAddress(ethPkt.getSourceMACAddress());
        
        ARP arp = new ARP();
        arp.setHardwareType(ARP.HW_TYPE_ETHERNET);
        arp.setProtocolType(ARP.PROTO_TYPE_IP);
        arp.setHardwareAddressLength((byte) Ethernet.DATALAYER_ADDRESS_LENGTH);
        arp.setProtocolAddressLength((byte) 4);
        arp.setOpCode(ARP.OP_REPLY);
        arp.setSenderHardwareAddress(instance.getVirtualMAC());
        arp.setSenderProtocolAddress(instance.getVirtualIP());
        arp.setTargetHardwareAddress(arpPkt.getSenderHardwareAddress());
        arp.setTargetProtocolAddress(arpPkt.getSenderProtocolAddress());
        
        arpReply.setPayload(arp);
        
        SwitchCommands.sendPacket(sw, (short) pktIn.getInPort(), arpReply);
    }

    /**
     * Handle new TCP connection (SYN packet).
     * Select backend server and install connection-specific rules.
     */
    private void handleNewConnection(IOFSwitch sw, Ethernet ethPkt, 
                                     IPv4 ipPkt, TCP tcpPkt,
                                     LoadBalancerInstance instance) {
        
        int clientIp = ipPkt.getSourceAddress();
        short clientPort = tcpPkt.getSourcePort();
        short serverPort = tcpPkt.getDestinationPort();
        
        // Pick a backend server (round-robin)
        int serverIp = instance.getNextHostIP();
        
        log.debug("New connection: {}:{} -> VIP:{} (selected {})", 
            ipToString(clientIp), clientPort & 0xFFFF,
            serverPort & 0xFFFF, ipToString(serverIp));
        
        // Need the server's MAC address
        byte[] serverMac = getHostMacAddress(serverIp);
        if (serverMac == null) {
            log.error("Can't find MAC for {}", ipToString(serverIp));
            return;
        }
        
        // Install bidirectional rules on all switches
        for (IOFSwitch switch_ : this.floodlightProv.getAllSwitchMap().values()) {
            installConnectionRules(switch_, instance, 
                clientIp, clientPort, serverIp, serverMac, serverPort);
        }
    }

    /**
     * Install bidirectional connection-specific rules.
     * Client->Server: rewrite destination to actual server
     * Server->Client: rewrite source to virtual IP
     */
    private void installConnectionRules(IOFSwitch sw, LoadBalancerInstance instance,
                                       int clientIp, short clientPort,
                                       int serverIp, byte[] serverMac, 
                                       short serverPort) {
        
        // Client -> Server rule
        OFMatch matchC2S = new OFMatch();
        matchC2S.setDataLayerType(OFMatch.ETH_TYPE_IPV4);
        matchC2S.setNetworkProtocol(OFMatch.IP_PROTO_TCP);
        matchC2S.setNetworkSource(clientIp);
        matchC2S.setNetworkDestination(instance.getVirtualIP());
        matchC2S.setTransportSource(OFMatch.IP_PROTO_TCP, clientPort);
        matchC2S.setTransportDestination(OFMatch.IP_PROTO_TCP, serverPort);
        
        java.util.List<OFAction> actionsC2S = new ArrayList<>();
        actionsC2S.add(new OFActionSetField(
            org.openflow.protocol.OFOXMFieldType.ETH_DST, serverMac));
        actionsC2S.add(new OFActionSetField(
            org.openflow.protocol.OFOXMFieldType.IPV4_DST, serverIp));
        
        java.util.List<OFInstruction> instsC2S = new ArrayList<>();
        instsC2S.add(new OFInstructionApplyActions(actionsC2S));
        instsC2S.add(new OFInstructionGotoTable(ShortestPathSwitching.table));
        
        SwitchCommands.installRule(sw, table, CONNECTION_RULE_PRIORITY,
            matchC2S, instsC2S, (short)IDLE_TIMEOUT, (short)IDLE_TIMEOUT);
        
        // Server -> Client rule
        OFMatch matchS2C = new OFMatch();
        matchS2C.setDataLayerType(OFMatch.ETH_TYPE_IPV4);
        matchS2C.setNetworkProtocol(OFMatch.IP_PROTO_TCP);
        matchS2C.setNetworkSource(serverIp);
        matchS2C.setNetworkDestination(clientIp);
        matchS2C.setTransportSource(OFMatch.IP_PROTO_TCP, serverPort);
        matchS2C.setTransportDestination(OFMatch.IP_PROTO_TCP, clientPort);
        
        java.util.List<OFAction> actionsS2C = new ArrayList<>();
        actionsS2C.add(new OFActionSetField(
            org.openflow.protocol.OFOXMFieldType.ETH_SRC, instance.getVirtualMAC()));
        actionsS2C.add(new OFActionSetField(
            org.openflow.protocol.OFOXMFieldType.IPV4_SRC, instance.getVirtualIP()));
        
        java.util.List<OFInstruction> instsS2C = new ArrayList<>();
        instsS2C.add(new OFInstructionApplyActions(actionsS2C));
        instsS2C.add(new OFInstructionGotoTable(ShortestPathSwitching.table));
        
        SwitchCommands.installRule(sw, table, CONNECTION_RULE_PRIORITY,
            matchS2C, instsS2C, (short)IDLE_TIMEOUT, (short)IDLE_TIMEOUT);
    }

    /**
     * Send TCP reset for packets that don't match any connection.
     * This happens when connections timeout.
     */
    private void sendTcpReset(IOFSwitch sw, OFPacketIn pktIn,
                             Ethernet ethPkt, IPv4 ipPkt, TCP tcpPkt) {
        
        log.debug("Sending TCP RST for timed-out connection");
        
        // Build RST packet
        Ethernet rstEth = new Ethernet();
        rstEth.setEtherType(Ethernet.TYPE_IPv4);
        rstEth.setSourceMACAddress(ethPkt.getDestinationMACAddress());
        rstEth.setDestinationMACAddress(ethPkt.getSourceMACAddress());
        
        IPv4 rstIp = new IPv4();
        rstIp.setProtocol(IPv4.PROTOCOL_TCP);
        rstIp.setSourceAddress(ipPkt.getDestinationAddress());
        rstIp.setDestinationAddress(ipPkt.getSourceAddress());
        rstIp.setTtl((byte) 64);
        
        TCP rstTcp = new TCP();
        rstTcp.setSourcePort(tcpPkt.getDestinationPort());
        rstTcp.setDestinationPort(tcpPkt.getSourcePort());
        rstTcp.setSequence(tcpPkt.getAcknowledge());
        rstTcp.setAcknowledge(tcpPkt.getSequence() + 1);
        rstTcp.setFlags((short) (TCP.TCP_FLAG_RST | TCP.TCP_FLAG_ACK));
        
        rstIp.setPayload(rstTcp);
        rstEth.setPayload(rstIp);
        
        SwitchCommands.sendPacket(sw, (short) pktIn.getInPort(), rstEth);
    }

    /**
     * Look up MAC address for a host given its IP.
     */
    private byte[] getHostMacAddress(int hostIp) {
        Iterator<? extends IDevice> devices = this.deviceProv.queryDevices(
            null, null, hostIp, null, null);
        
        if (devices.hasNext()) {
            IDevice device = devices.next();
            return MACAddress.valueOf(device.getMACAddress()).toBytes();
        }
        
        return null;
    }

    /**
     * Format IP address for logging.
     */
    private String ipToString(int ip) {
        return String.format("%d.%d.%d.%d",
            (ip >> 24) & 0xFF, (ip >> 16) & 0xFF,
            (ip >> 8) & 0xFF, ip & 0xFF);
    }
}

/**
 * Represents a single load balancer instance (virtual IP + backend hosts).
 * Handles round-robin server selection.
 */
class LoadBalancerInstance {
    private int virtualIP;
    private byte[] virtualMAC;
    private int[] hosts;
    private int nextHostIndex;
    
    public LoadBalancerInstance(int virtualIP, byte[] virtualMAC, int[] hosts) {
        this.virtualIP = virtualIP;
        this.virtualMAC = virtualMAC;
        this.hosts = hosts;
        this.nextHostIndex = 0;
    }
    
    public int getVirtualIP() {
        return virtualIP;
    }
    
    public byte[] getVirtualMAC() {
        return virtualMAC;
    }
    
    /**
     * Get next host using round-robin.
     * Synchronized to handle concurrent connection attempts.
     */
    public synchronized int getNextHostIP() {
        int host = hosts[nextHostIndex];
        nextHostIndex = (nextHostIndex + 1) % hosts.length;
        return host;
    }
}