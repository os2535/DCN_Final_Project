package edu.brown.cs.sdn.apps.sps;

import edu.brown.cs.sdn.apps.util.Host;
import edu.brown.cs.sdn.apps.util.SwitchCommands;
import net.floodlightcontroller.core.IFloodlightProviderService;
import net.floodlightcontroller.core.IOFSwitch;
import net.floodlightcontroller.core.IOFSwitch.PortChangeType;
import net.floodlightcontroller.core.IOFSwitchListener;
import net.floodlightcontroller.core.ImmutablePort;
import net.floodlightcontroller.core.module.FloodlightModuleContext;
import net.floodlightcontroller.core.module.FloodlightModuleException;
import net.floodlightcontroller.core.module.IFloodlightModule;
import net.floodlightcontroller.core.module.IFloodlightService;
import net.floodlightcontroller.devicemanager.IDevice;
import net.floodlightcontroller.devicemanager.IDeviceService;
import net.floodlightcontroller.linkdiscovery.ILinkDiscoveryService;
import net.floodlightcontroller.routing.Link;
import org.openflow.protocol.OFMatch;
import org.openflow.protocol.OFOXMFieldType;
import org.openflow.protocol.action.OFAction;
import org.openflow.protocol.action.OFActionOutput;
import org.openflow.protocol.instruction.OFInstruction;
import org.openflow.protocol.instruction.OFInstructionApplyActions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;

/**
 * Shortest path switching application for SDN.
 * Computes shortest paths using Bellman-Ford and installs forwarding rules.
 * 
 * Extra credit implementations:
 * - Spanning tree for loop-free broadcast forwarding
 * - ECMP for load balancing across equal-cost paths
 */
public class ShortestPathSwitching implements IFloodlightModule, IOFSwitchListener {
    
    public static final String MODULE_NAME = ShortestPathSwitching.class.getSimpleName();
    
    // Table ID for our rules
    public static int table;
    
    // Priority levels - ECMP needs higher priority than default rules
    private static final int ECMP_PRIORITY_EVEN = SwitchCommands.DEFAULT_PRIORITY + 2;
    private static final int ECMP_PRIORITY_ODD = SwitchCommands.DEFAULT_PRIORITY + 1;
    private static final int BROADCAST_PRIORITY = SwitchCommands.DEFAULT_PRIORITY - 1;
    
    private IFloodlightProviderService floodlightProv;
    private ILinkDiscoveryService linkDiscProv;
    private IDeviceService deviceProv;
    
    protected static Logger log;
    
    // Spanning tree edges for broadcast - computed via Prim's algorithm
    private Set<Link> spanningTreeEdges;

    @Override
    public String getName() {
        return MODULE_NAME;
    }

    @Override
    public boolean isCallbackOrderingPrereq(String type, String name) {
        return false;
    }

    @Override
    public boolean isCallbackOrderingPostreq(String type, String name) {
        return false;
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
        deps.add(ILinkDiscoveryService.class);
        deps.add(IDeviceService.class);
        return deps;
    }

    @Override
    public void init(FloodlightModuleContext context) throws FloodlightModuleException {
        log = LoggerFactory.getLogger(MODULE_NAME);
        
        Map<String, String> config = context.getConfigParams(this);
        table = Integer.parseInt(config.get("table"));
        
        floodlightProv = context.getServiceImpl(IFloodlightProviderService.class);
        linkDiscProv = context.getServiceImpl(ILinkDiscoveryService.class);
        deviceProv = context.getServiceImpl(IDeviceService.class);
        
        spanningTreeEdges = new HashSet<>();
        
        log.info("ShortestPathSwitching initialized (table={})", table);
    }

    @Override
    public void startUp(FloodlightModuleContext context) {
        floodlightProv.addOFSwitchListener(this);
        log.info("ShortestPathSwitching started");
    }

    // Switch event handlers - topology changes trigger recomputation
    
    @Override
    public void switchAdded(long switchId) {
        log.info("Switch s{} added", switchId);
        recomputePaths();
    }

    @Override
    public void switchRemoved(long switchId) {
        log.info("Switch s{} removed", switchId);
        recomputePaths();
    }

    @Override
    public void switchActivated(long switchId) {
        // Don't need to do anything here
    }

    @Override
    public void switchPortChanged(long switchId, ImmutablePort port, PortChangeType type) {
        log.info("Switch s{} port {} changed ({})", switchId, port.getPortNumber(), type);
        recomputePaths();
    }

    @Override
    public void switchChanged(long switchId) {
        // Nothing to do
    }

    /**
     * Main path computation and installation routine.
     * Called whenever topology changes.
     */
    private void recomputePaths() {
        log.info("Recomputing all paths...");
        
        // Clear old rules first
        for (IOFSwitch sw : getSwitches()) {
            SwitchCommands.removeRules(sw, table, null);
        }
        
        // Extra credit: compute spanning tree for broadcasts
        buildSpanningTree();
        installBroadcastRules();
        
        // Install shortest path rules for each host
        Collection<Host> hosts = getHosts();
        for (Host h : hosts) {
            if (h.isAttachedToSwitch()) {
                installPathsToHost(h);
            }
        }
        
        log.info("Path computation complete ({} hosts)", hosts.size());
    }

    /**
     * Compute and install shortest path rules to reach a destination host.
     * Uses modified Bellman-Ford that tracks all equal-cost paths for ECMP.
     */
    private void installPathsToHost(Host dstHost) {
        IOFSwitch dstSwitch = dstHost.getSwitch();
        int dstPort = dstHost.getPort();
        int dstIp = dstHost.getIPv4Address();
        
        // Run Bellman-Ford from the destination switch
        Map<Long, Integer> distances = new HashMap<>();
        Map<Long, List<Link>> pathsTo = new HashMap<>();  // Track all equal-cost paths
        
        runBellmanFord(dstSwitch.getId(), distances, pathsTo);
        
        // Install rules on each switch
        for (IOFSwitch sw : getSwitches()) {
            long swId = sw.getId();
            
            if (swId == dstSwitch.getId()) {
                // This is the destination switch - forward directly to host
                installBasicRule(sw, dstIp, dstPort);
                
            } else if (pathsTo.containsKey(swId)) {
                List<Link> nextHops = pathsTo.get(swId);
                
                if (nextHops.size() == 1) {
                    // Single path - install normal rule
                    int outPort = nextHops.get(0).getSrc();
                    installBasicRule(sw, dstIp, outPort);
                    
                } else if (nextHops.size() > 1) {
                    // Multiple equal-cost paths - use ECMP
                    installECMPRules(sw, dstIp, nextHops);
                }
            }
            // else: switch not reachable (disconnected topology)
        }
    }

    /**
     * Bellman-Ford shortest path algorithm.
     * Modified to track ALL equal-cost paths for ECMP support.
     */
    private void runBellmanFord(long srcId, Map<Long, Integer> distances, 
                                Map<Long, List<Link>> pathsTo) {
        
        // Initialize
        Collection<IOFSwitch> switches = getSwitches();
        for (IOFSwitch sw : switches) {
            distances.put(sw.getId(), Integer.MAX_VALUE);
            pathsTo.put(sw.getId(), new ArrayList<>());
        }
        distances.put(srcId, 0);
        
        Collection<Link> links = getLinks();
        
        // Standard Bellman-Ford relaxation
        for (int i = 0; i < switches.size() - 1; i++) {
            boolean changed = false;
            
            for (Link link : links) {
                long u = link.getSrc();
                long v = link.getDst();
                
                if (distances.get(u) == Integer.MAX_VALUE) continue;
                
                int newDist = distances.get(u) + 1;  // All edges have weight 1
                int oldDist = distances.get(v);
                
                if (newDist < oldDist) {
                    // Found better path
                    distances.put(v, newDist);
                    List<Link> paths = new ArrayList<>();
                    paths.add(link);
                    pathsTo.put(v, paths);
                    changed = true;
                    
                } else if (newDist == oldDist && oldDist != Integer.MAX_VALUE) {
                    // Found equal-cost path - add it for ECMP
                    pathsTo.get(v).add(link);
                    changed = true;
                }
            }
            
            if (!changed) break;  // Early termination optimization
        }
    }

    /**
     * Install a basic forwarding rule (single path case).
     */
    private void installBasicRule(IOFSwitch sw, int dstIp, int outPort) {
        OFMatch match = new OFMatch();
        match.setDataLayerType(OFMatch.ETH_TYPE_IPV4);
        match.setNetworkDestination(dstIp);
        
        OFAction action = new OFActionOutput(outPort);
        OFInstruction instruction = new OFInstructionApplyActions(
            Collections.singletonList(action));
        
        SwitchCommands.installRule(
            sw, table, SwitchCommands.DEFAULT_PRIORITY, match,
            Collections.singletonList(instruction),
            SwitchCommands.NO_TIMEOUT, SwitchCommands.NO_TIMEOUT);
    }

    /**
     * Extra credit: Install ECMP rules for multiple equal-cost paths.
     * Uses TCP port parity (even/odd) to select path.
     */
    private void installECMPRules(IOFSwitch sw, int dstIp, List<Link> paths) {
        // For simplicity, only use first two paths
        int path1Port = paths.get(0).getSrc();
        int path2Port = paths.size() > 1 ? paths.get(1).getSrc() : path1Port;
        
        // Rule 1: Even TCP destination ports -> path 1
        OFMatch matchEven = new OFMatch();
        matchEven.setDataLayerType(OFMatch.ETH_TYPE_IPV4);
        matchEven.setNetworkProtocol(OFMatch.IP_PROTO_TCP);
        matchEven.setNetworkDestination(dstIp);
        // Match last bit = 0 (even ports)
        matchEven.setTransportDestination(OFMatch.IP_PROTO_TCP, (short)0, (short)0x0001);
        
        OFAction action1 = new OFActionOutput(path1Port);
        OFInstruction inst1 = new OFInstructionApplyActions(
            Collections.singletonList(action1));
        
        SwitchCommands.installRule(
            sw, table, ECMP_PRIORITY_EVEN, matchEven,
            Collections.singletonList(inst1),
            SwitchCommands.NO_TIMEOUT, SwitchCommands.NO_TIMEOUT);
        
        // Rule 2: Odd TCP destination ports -> path 2
        if (paths.size() > 1) {
            OFMatch matchOdd = new OFMatch();
            matchOdd.setDataLayerType(OFMatch.ETH_TYPE_IPV4);
            matchOdd.setNetworkProtocol(OFMatch.IP_PROTO_TCP);
            matchOdd.setNetworkDestination(dstIp);
            // Match last bit = 1 (odd ports)
            matchOdd.setTransportDestination(OFMatch.IP_PROTO_TCP, (short)1, (short)0x0001);
            
            OFAction action2 = new OFActionOutput(path2Port);
            OFInstruction inst2 = new OFInstructionApplyActions(
                Collections.singletonList(action2));
            
            SwitchCommands.installRule(
                sw, table, ECMP_PRIORITY_ODD, matchOdd,
                Collections.singletonList(inst2),
                SwitchCommands.NO_TIMEOUT, SwitchCommands.NO_TIMEOUT);
        }
        
        // Rule 3: Default (non-TCP or fallback)
        installBasicRule(sw, dstIp, path1Port);
    }

    /**
     * Extra credit: Compute spanning tree using Prim's algorithm.
     * Used for loop-free broadcast forwarding.
     */
    private void buildSpanningTree() {
        spanningTreeEdges.clear();
        
        Collection<IOFSwitch> switches = getSwitches();
        if (switches.isEmpty()) return;
        
        Set<Long> inTree = new HashSet<>();
        Set<Long> notInTree = new HashSet<>();
        
        // Start with arbitrary switch
        IOFSwitch root = switches.iterator().next();
        inTree.add(root.getId());
        
        for (IOFSwitch sw : switches) {
            if (sw.getId() != root.getId()) {
                notInTree.add(sw.getId());
            }
        }
        
        // Prim's algorithm: repeatedly add minimum edge
        Collection<Link> links = getLinks();
        while (!notInTree.isEmpty()) {
            Link bestLink = null;
            
            // Find edge from tree to non-tree with minimum weight
            // (all weights are 1, so just find any edge)
            for (Link link : links) {
                long src = link.getSrc();
                long dst = link.getDst();
                
                if (inTree.contains(src) && notInTree.contains(dst)) {
                    bestLink = link;
                    break;
                } else if (inTree.contains(dst) && notInTree.contains(src)) {
                    // Need to flip the link direction
                    bestLink = new Link(dst, link.getDstPort(), src, link.getSrcPort());
                    break;
                }
            }
            
            if (bestLink == null) {
                // Disconnected graph
                break;
            }
            
            spanningTreeEdges.add(bestLink);
            inTree.add(bestLink.getDst());
            notInTree.remove(bestLink.getDst());
        }
        
        log.debug("Built spanning tree with {} edges", spanningTreeEdges.size());
    }

    /**
     * Extra credit: Install broadcast forwarding rules using spanning tree.
     */
    private void installBroadcastRules() {
        // Figure out which ports are part of spanning tree for each switch
        Map<Long, Set<Integer>> spanningPorts = new HashMap<>();
        
        for (IOFSwitch sw : getSwitches()) {
            spanningPorts.put(sw.getId(), new HashSet<>());
        }
        
        // Add spanning tree ports
        for (Link link : spanningTreeEdges) {
            spanningPorts.get(link.getSrc()).add(link.getSrcPort());
            spanningPorts.get(link.getDst()).add(link.getDstPort());
        }
        
        // Add host ports
        for (Host h : getHosts()) {
            if (h.isAttachedToSwitch()) {
                spanningPorts.get(h.getSwitch().getId()).add(h.getPort());
            }
        }
        
        // Install broadcast rules
        for (IOFSwitch sw : getSwitches()) {
            Set<Integer> ports = spanningPorts.get(sw.getId());
            if (ports.isEmpty()) continue;
            
            OFMatch match = new OFMatch();
            match.setDataLayerType(OFMatch.ETH_TYPE_IPV4);
            match.setDataLayerDestination("FF:FF:FF:FF:FF:FF");
            
            List<OFAction> actions = new ArrayList<>();
            for (int port : ports) {
                actions.add(new OFActionOutput(port));
            }
            
            OFInstruction instruction = new OFInstructionApplyActions(actions);
            
            SwitchCommands.installRule(
                sw, table, BROADCAST_PRIORITY, match,
                Collections.singletonList(instruction),
                SwitchCommands.NO_TIMEOUT, SwitchCommands.NO_TIMEOUT);
        }
    }

    // Helper methods to get topology info
    
    private Collection<Host> getHosts() {
        return Host.getHosts();
    }

    private Collection<IOFSwitch> getSwitches() {
        return floodlightProv.getAllSwitchMap().values();
    }

    private Collection<Link> getLinks() {
        return linkDiscProv.getLinks().keySet();
    }
}