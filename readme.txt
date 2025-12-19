SDN Routing and Load Balancing Project - Implementation Notes
================================================================

PART 3: Shortest-Path Switching
--------------------------------

Basic Approach:
We use Bellman-Ford to compute shortest paths from each destination back to all source switches. Running the algorithm "backwards" like this simplifies rule installation - for any given switch, we immediately know which port leads toward the destination.

Why Bellman-Ford instead of Dijkstra? Mainly because it was easier to modify for ECMP. Bellman-Ford naturally lets you track multiple predecessors when paths have equal cost. Plus it's more robust if we ever want to add weighted edges (though we don't currently).

The algorithm runs in O(VE) time where V is switches and E is links. That's slower than Dijkstra's O(E + V log V), but we only recompute when topology changes, so it's not a bottleneck in practice.

Key Data Structures:
- distances: Map<Long, Integer> - shortest distance from source to each switch
- pathsTo: Map<Long, List<Link>> - ALL links that provide shortest paths (for ECMP)

The tricky part was handling the destination switch itself. Bellman-Ford gives it distance 0, but we still need to install a rule forwarding to the host's actual port. Took me a while to figure out why packets were getting stuck at the last hop.

Topology Changes:
When switches join/leave or links go up/down, we just recompute everything. This is inefficient - only some paths actually change - but it's simple and works fine. The alternative would be incremental updates, but that adds a lot of complexity.

One thing to watch: there's a brief inconsistent window during recomputation where some switches have old rules and some have new. Usually not a problem, but worth being aware of.


Extra Credit 1: Spanning Tree for Broadcasts
--------------------------------------------

Problem: Broadcast packets loop forever in networks with cycles. We need some way to prevent this.

Solution: Compute a spanning tree using Prim's algorithm, then only forward broadcasts along tree edges.

Prim's Algorithm:
1. Start with arbitrary root switch in the tree
2. Repeatedly find minimum-weight edge connecting tree to non-tree vertex
3. Add that edge and vertex to tree
4. Continue until all vertices included (or graph disconnected)

Since all our edges have weight 1, any edge connecting tree to non-tree is equally good. So we just take the first one we find.

Once we have the tree, broadcast forwarding is straightforward: match on destination MAC FF:FF:FF:FF:FF:FF and output to all ports that are part of the spanning tree (plus host ports).

These broadcast rules get lower priority than unicast rules so they don't interfere with normal traffic.


Extra Credit 2: ECMP
--------------------

When Bellman-Ford finds multiple paths with the same length, we'd like to use all of them rather than arbitrarily picking one.

The challenge: We can't do per-packet load balancing because TCP needs in-order delivery. Packets taking different paths might arrive out of order, causing retransmissions.

Our solution: Use TCP destination port as a hash function. Even ports go one way, odd ports go the other way. This keeps all packets in a flow on the same path while distributing different flows across paths.

Implementation uses OpenFlow wildcards to match on the last bit of the port number:
- Match port & 0x0001 == 0 -> even ports -> path 1 (priority 52)
- Match port & 0x0001 == 1 -> odd ports -> path 2 (priority 51)
- Default rule for non-TCP traffic -> path 1 (priority 50)

Limitations:
- Only uses first two paths even if more exist
- Simple hash might give uneven distribution with weird traffic patterns
- A 5-tuple hash would be better but OpenFlow 1.3 doesn't support it

The priority scheme is important. ECMP rules must have higher priority than the default routing rule, otherwise they never match.


PART 4: Load Balancer
---------------------

Design Philosophy:
The load balancer is stateful (needs to remember which server handles each connection), but we don't keep that state in the controller. Instead, we push it to the switches as flow rules. This makes it more scalable - the controller only gets involved for new connections.

Three Types of Rules:
1. TCP rules (priority 60) - Send TCP packets to controller so we can check for SYN
2. ARP rules (priority 50) - Send ARP requests to controller so we can reply with virtual MAC
3. Default rules (priority 40) - Send everything else to routing table

When a switch joins, we install all three rule types for each virtual IP.

New Connection Flow:
1. Client sends SYN to virtual IP
2. Switch matches high-priority TCP rule, sends to controller
3. Controller picks backend server using round-robin
4. Controller installs bidirectional connection-specific rules (priority 100)
5. Subsequent packets match connection rules, get rewritten, forwarded by routing

Connection-Specific Rules:
These rules match on the full 5-tuple: src IP, dst IP, src port, dst port, protocol.

Client->Server direction:
- Rewrite destination IP to actual server IP
- Rewrite destination MAC to server MAC
- Then goto routing table

Server->Client direction:
- Rewrite source IP to virtual IP
- Rewrite source MAC to virtual MAC
- Then goto routing table

This makes the redirection completely transparent. Client thinks it's talking to the virtual IP. Server thinks it's talking directly to the client.

Rules have 20-second idle timeout. If no packets for 20 seconds, rules automatically disappear. This handles connection cleanup without explicit tracking.

One gotcha: We install rules on ALL switches, not just the ones on the path. This is inefficient but necessary because we don't know which path the routing application will choose. If we only installed on what we thought was the path, a topology change could break things.

Round-Robin Implementation:
The LoadBalancerInstance class keeps an array of backend server IPs and an index. Each time we need to pick a server, we return hosts[index] and increment index modulo array length.

Made getNextHostIP() synchronized to handle concurrent SYNs, though in practice the controller processes messages sequentially so it might not be necessary.

ARP Handling:
Before clients can connect to the virtual IP, they need to resolve its MAC address. When an ARP request arrives, we construct a reply with the virtual MAC and send it back.

Getting all the ARP fields right was annoying - hardware type, protocol type, opcode, address lengths, sender/target addresses. Initially I set the reply destination to broadcast which worked but was inefficient.

TCP Reset:
When we get a non-SYN TCP packet that doesn't match any connection rule, it means the connection timed out or never existed. We send a TCP RST to cleanly close the connection.

The sequence numbers in the RST matter - TCP won't accept it if they're wrong. We use the client's ACK number as our sequence, and client's SEQ+1 as our ACK. Took a few tries to get this right.


Multiple Tables:
The load balancer (table 0) and routing (table 1) work together using OpenFlow's multiple table feature. Packets hit load balancer first. If they match load balancer rules, destination gets rewritten. Then they go to routing table to figure out how to get there.

This separation is nice because each application can be developed independently. Load balancer doesn't need to understand routing. Routing doesn't need to know about virtual IPs.


Testing Approach:
------------------

Used Mininet with various topologies - linear, tree, and custom topologies with loops. The loop topologies are important because they stress-test the spanning tree logic.

For basic testing, Mininet's pingall command is invaluable. If pingall passes, at least basic connectivity works.

For detailed debugging, tcpdump on individual switch interfaces shows exactly which path packets take. Also used ovs-ofctl dump-flows to inspect flow tables and ovs-appctl ofproto/trace to trace packet processing.

For load balancer testing, ran Python's SimpleHTTPServer on backend hosts and made curl requests. Checked server logs to verify round-robin distribution.

ECMP testing required generating traffic with different port numbers and monitoring both paths with tcpdump. Used bash loops to make multiple connections.

Performance observations:
- Path computation for 10 switches, 20 hosts: <100ms
- Rule installation is the bottleneck (several hundred ms for 10 switches)
- First packet of each connection sees high latency (controller round-trip)
- Subsequent packets forwarded at line rate

With 100 concurrent connections and 10 switches, we have 2000 flow rules installed (two per connection per switch). Modern switches handle this fine, but it could be an issue with older hardware.


Known Issues and Limitations:
-----------------------------

1. Recomputing all paths on every topology change is inefficient. Could do incremental updates but adds complexity.

2. ECMP only uses first two paths even if more equal-cost paths exist.

3. Load balancer doesn't do health checking. If a backend server dies, new connections still get assigned to it.

4. Installing connection rules on all switches is wasteful. Only need them on switches in the actual path.

5. Round-robin isn't ideal for all scenarios. Least-connections would be better for uneven request loads.

6. No protection against SYN floods. An attacker could exhaust flow tables by opening many connections.

7. Race condition during topology changes - some switches might get old rules, some new rules, leading to temporary inconsistency.


Code Organization:
------------------

ShortestPathSwitching.java:
- recomputePaths() - main entry point, called on topology changes
- installPathsToHost() - compute and install paths to one destination
- runBellmanFord() - shortest path algorithm (modified for ECMP)
- installBasicRule() - install single-path forwarding rule
- installECMPRules() - install multi-path forwarding rules
- buildSpanningTree() - Prim's algorithm for broadcast tree
- installBroadcastRules() - install rules for loop-free flooding

LoadBalancer.java:
- receive() - handle PacketIn messages (main entry point)
- installInitialRules() - install rules when switch joins
- handleArpRequest() - respond to ARP requests for virtual IP
- handleNewConnection() - select server and install connection rules
- installConnectionRules() - install bidirectional rewrite rules
- sendTcpReset() - send RST for timed-out connections
- LoadBalancerInstance - helper class for round-robin selection


What I'd Do Differently:
------------------------

If I were starting over, I'd probably use Dijkstra instead of Bellman-Ford. The ECMP modification would be trickier, but the performance difference might matter at scale.

For the load balancer, maintaining connection state in the controller rather than pushing everything to switches might actually be simpler and not much slower. The current approach is elegant but maybe over-engineered.

Would definitely add health checking for backend servers. Currently if a server fails, we keep sending connections to it, which is not great.

The SYN flood vulnerability is concerning. Should at least add some basic rate limiting per source IP.


References:
-----------

OpenFlow 1.3 spec - for understanding match fields and actions
Floodlight API docs - controller development
Open vSwitch docs - for debugging flow tables
Various Stack Overflow posts - for solving random issues

Bellman-Ford and Prim's are standard algorithms from any algorithms textbook.