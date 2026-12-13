/*
 * Copyright (c) 2022 - 2023 trinity-tech.io
 * Copyright (c) 2023 -      bosonnetwork.io
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package io.bosonnetwork.kademlia.rpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import net.datafaker.Faker;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import io.vertx.junit5.Timeout;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;

import io.bosonnetwork.Id;
import io.bosonnetwork.Identity;
import io.bosonnetwork.NodeInfo;
import io.bosonnetwork.PeerInfo;
import io.bosonnetwork.Value;
import io.bosonnetwork.crypto.CryptoIdentity;
import io.bosonnetwork.crypto.Random;
import io.bosonnetwork.crypto.Signature;
import io.bosonnetwork.kademlia.impl.KadContext;
import io.bosonnetwork.kademlia.impl.Network;
import io.bosonnetwork.kademlia.impl.TestKadContext;
import io.bosonnetwork.kademlia.protocol.FindPeerRequest;
import io.bosonnetwork.kademlia.protocol.FindValueRequest;
import io.bosonnetwork.kademlia.protocol.Message;
import io.bosonnetwork.kademlia.security.Blacklist;
import io.bosonnetwork.utils.AddressUtils;
import io.bosonnetwork.vertx.BosonVerticle;

@ExtendWith(VertxExtension.class)
public class RPCServerTests {
	private static final int TEST_MESSAGES = 1000;

	private static final Faker faker = new Faker();

	@SuppressWarnings("ConstantConditions")
	private static final String localAddr = AddressUtils.getDefaultNetworkAddress(Inet4Address.class).getHostAddress();

	private final static Map<Id, Value> values = new HashMap<>();
	private final static Map<Id, List<PeerInfo>> peers = new HashMap<>();

	static class TestNode extends BosonVerticle {
		final Identity identity;
		final String host;
		final int port;
		KadContext kadContext;
		RpcServer rpcServer;

		private final NodeInfo nodeInfo;

		private boolean simulateAbnormal;
		private boolean simulateWrongMethod;

		int sendFailed = 0;

		int sentMessages = 0;
		int receivedMessages = 0;

		int sentRequests = 0;
		int receivedRequests = 0;

		int sentResponses = 0;
		int receivedResponses = 0;

		int sentErrors = 0;
		int receivedErrors = 0;

		int sentUnknowns = 0;

		int timeoutCalls = 0;
		int manualTimeouts = 0;

		public TestNode(String host, int port) {
			this.host = host;
			this.port = port;

			this.identity = new CryptoIdentity();
			this.nodeInfo = NodeInfo.of(identity.getId(), host, port);

			this.simulateAbnormal = false;
		}

		public Network getNetwork() {
			return Network.IPv4;
		}

		@Override
		protected void prepare(Vertx vertx, Context context) {
			super.prepare(vertx, context);

			kadContext = new TestKadContext(context, identity, Network.IPv4).setDeveloperMode(false);
			rpcServer = new RpcServer(kadContext, host, port, Blacklist.empty(), true, null);
			rpcServer.setMessageHandler(this::onMessage);
			rpcServer.setCallTimeoutHandler(this::callTimeout);
		}

		@Override
		protected Future<Void> deploy() {
			return rpcServer.start();
		}

		@Override
		protected Future<Void> undeploy() {
			if (rpcServer != null)
				return rpcServer.stop().andThen(ar -> rpcServer = null);
			else
				return Future.succeededFuture();
		}

		public NodeInfo getNodeInfo() {
			return nodeInfo;
		}

		public void setSimulateAbnormal(boolean simulateAbnormal) {
			this.simulateAbnormal = simulateAbnormal;
		}

		public void setSimulateWrongMethod(boolean simulateWrongMethod) {
			this.simulateWrongMethod = simulateWrongMethod;
		}

		protected void sendCall(RpcCall call) {
			//noinspection CodeBlock2Expr
			runOnContext(v -> {
				rpcServer.sendCall(call).andThen(ar -> {
					if (ar.succeeded()) {
						sentMessages++;
						sentRequests++;
						if (call.getRequest().getMethod() == Message.Method.UNKNOWN)
							sentUnknowns++;
					} else {
						sendFailed++;
					}
				});
			});
		}

		protected void sendMessage(Message message) {
			//noinspection CodeBlock2Expr
			runOnContext(v -> {
				rpcServer.sendMessage(message).andThen(ar -> {
					if (ar.succeeded()) {
						sentMessages++;
						if (message.isRequest())
							sentRequests++;
						else if (message.isResponse())
							sentResponses++;
						else if (message.isError())
							sentErrors++;

						if (message.getMethod() == Message.Method.UNKNOWN)
							sentUnknowns++;
					} else {
						sendFailed++;
						System.out.println("Failed to send message: " + message);
					}
				});
			});
		}

		@SuppressWarnings("unchecked")
		private void onRequest(Message message) {
			Message response;

			if (simulateWrongMethod) {
				// Always reply with a response whose method differs from the request's method.
				response = Message.message(Message.Type.RESPONSE, Message.Method.UNKNOWN, message.getTxid(), null);
				response.setRemote(message.getId(), message.getRemoteAddress());
				sendMessage(response);
				return;
			}

			if (simulateAbnormal) {
				double chance = Random.random().nextDouble();
				if (chance < 0.1) {
					// 10% chance of a timeout
					manualTimeouts++;
					return;
				} else if (chance > 0.9) {
					// 10% chance of error response
					response = Message.error(message.getMethod(), message.getTxid(), 12345, "Test error");
					response.setRemote(message.getId(), message.getRemoteAddress());
					sendMessage(response);
					return;
				} else if (chance > 0.8 && chance < 0.9) {
					// 10% chance of wrong response
					response = Message.message(Message.Type.RESPONSE, Message.Method.UNKNOWN, message.getTxid(), null);
					response.setRemote(message.getId(), message.getRemoteAddress());
					sendMessage(response);
					return;
				}
			}

			response = switch (message.getMethod()) {
				case PING -> Message.pingResponse(message.getTxid());
				case FIND_NODE -> Message.findNodeResponse(message.getTxid(), createRandomNodes(8), null, 0);
				case FIND_VALUE -> {
					FindValueRequest body = message.getBody();
					if (values.containsKey(body.getTarget()))
						yield Message.findValueResponse(message.getTxid(), values.get(body.getTarget()));
					else
						yield Message.findValueResponse(message.getTxid(), createRandomNodes(8), null);
				}
				case STORE_VALUE -> Message.storeValueResponse(message.getTxid());
				case FIND_PEER -> {
					FindPeerRequest body = message.getBody();
					if (peers.containsKey(body.getTarget()))
						yield Message.findPeerResponse(message.getTxid(), peers.get(body.getTarget()));
					else
						yield Message.findPeerResponse(message.getTxid(), createRandomNodes(8), null);
				}
				case ANNOUNCE_PEER -> Message.announcePeerResponse(message.getTxid());
				default -> Message.error(message.getMethod(), message.getTxid(), 1000, "Test error");
			};

			response.setRemote(message.getId(), message.getRemoteAddress());
			sendMessage(response);
		}

		private void onMessage(Message message) {
			receivedMessages++;

			if (message.isRequest()) {
				receivedRequests++;
				onRequest(message);
			} else if (message.isResponse()) {
				receivedResponses++;
			} else if (message.isError()) {
				receivedErrors++;
			}
		}

		private void callTimeout(RpcCall call) {
			System.out.println(">>>>>>>> RPC call timed out: " + call.getTxid());
			timeoutCalls++;
		}

		@Override
		public String toString() {
			//noinspection StringBufferReplaceableByString
			StringBuilder repr = new StringBuilder(160);

			repr.append("Statistics[").append(identity.getId()).append("]:\n")
					.append("  - sentFailed = ").append(sendFailed).append('\n')
					.append("  - sentMessages = ").append(sentMessages).append('\n')
					.append("  - receivedMessages = ").append(receivedMessages).append('\n')
					.append("  - sentRequests = ").append(sentRequests).append('\n')
					.append("  - receivedRequests = ").append(receivedRequests).append('\n')
					.append("  - sentResponses = ").append(sentResponses).append('\n')
					.append("  - receivedResponses = ").append(receivedResponses).append('\n')
					.append("  - sentErrors = ").append(sentErrors).append('\n')
					.append("  - receivedErrors = ").append(receivedErrors).append('\n')
					.append("  - sentUnknowns = ").append(sentUnknowns).append('\n')
					.append("  - timeoutCalls = ").append(timeoutCalls).append('\n')
					.append("  - manualTimeouts = ").append(manualTimeouts).append("\n\n");

			return repr.toString();
		}
	}

	@SuppressWarnings("SameParameterValue")
	protected static List<NodeInfo> createRandomNodes(int count) {
		List<NodeInfo> nodes = new ArrayList<>();
		for (int i = 0; i < count; i++)
			nodes.add(NodeInfo.of(Id.random(), faker.internet().getPublicIpV4Address(), 39001));

		return nodes;
	}

	protected static PeerInfo createPeerInfo() {
		PeerInfo peer = switch (Random.random().nextInt(0, 5)) {
			case 1 -> PeerInfo.builder().endpoint(faker.internet().url()).build();
			case 2 -> PeerInfo.builder().node(new CryptoIdentity()).endpoint("tcp:///203.0.113.10:" +  + faker.internet().port()).build();
			case 3 -> PeerInfo.builder().node(new CryptoIdentity()).endpoint(faker.internet().url()).build();
			default -> PeerInfo.builder().endpoint("tcp:///203.0.113.10:" + faker.internet().port()).build();
		};

		peers.put(peer.getId(), List.of(peer));
		return peer;
	}

	/**
	 * Stores {@code count} peers under one id, capped at what a FIND_PEER response can carry.
	 * <p>
	 * The test responder answers with the whole stored list, where the real one trims it to the packet
	 * budget first ({@code DHT.fitPeers}). Without the cap the fixture builds responses the RPC layer
	 * now refuses to send - a datagram over the MTU is fragmented, and a fragmented UDP datagram is lost
	 * entirely if any one fragment is lost - which is the transport being right and the fixture being
	 * unrealistic. Four authenticated peers is roughly 1000 bytes against the 1400-byte IPv4 budget.
	 * </p>
	 */
	protected static Id createPeerInfo(int count) {
		Signature.KeyPair keyPair = Signature.KeyPair.random();
		Id id = Id.of(keyPair.publicKey().bytes());

		List<PeerInfo> infos = new ArrayList<>();
		for (int i = 0; i < Math.min(count, 4); i++) {
			PeerInfo peer = switch (Random.random().nextInt(0, 5)) {
				case 1 -> PeerInfo.builder().key(keyPair).endpoint("http://foo.example.com/").build();
				case 2 -> PeerInfo.builder().key(keyPair).endpoint("tcp://203.0.113.10:1234").build();
				case 3 -> PeerInfo.builder().key(keyPair).node(new CryptoIdentity()).endpoint("http://bar.example.com/").build();
				default -> PeerInfo.builder().key(keyPair).node(new CryptoIdentity()).endpoint("http://abc.example.com/").build();
			};

			infos.add(peer);
		}

		peers.put(id, infos);
		return id;
	}

	protected static Value createValue() {
		try {
			Value value = switch (Random.random().nextInt(0, 3)) {
				case 0 -> Value.immutableBuilder().data(faker.lorem().paragraph().getBytes()).build();
				case 1 -> Value.signedBuilder().data(faker.lorem().paragraph().getBytes()).build();
				case 2 -> Value.encryptedBuilder().recipient(Id.of(Signature.KeyPair.random().publicKey().bytes()))
						.data(faker.lorem().paragraph().getBytes()).build();
				default -> Value.immutableBuilder().sequenceNumber(2).data(faker.lorem().paragraph().getBytes()).build();
			};

			values.put(value.getId(), value);
			return value;
		} catch (Exception e) {
			throw new RuntimeException(e);
		}
	}

	@BeforeEach
	void setUp() {
		values.clear();
		peers.clear();
	}

	@Test
	@Timeout(value = TEST_MESSAGES / 2, timeUnit = TimeUnit.SECONDS)
	public void testGoodMessages(Vertx vertx, VertxTestContext context) {
		//noinspection ExtractMethodRecommender
		CyclicBarrier barrier = new CyclicBarrier(2);

		BiConsumer<TestNode, TestNode> testRoutine = (local, remote) -> {
			try {
				barrier.await();
			} catch (InterruptedException | BrokenBarrierException e) {
				System.out.println("Failed to wait for barrier: " + e.getMessage());
				return;
			}

			for (int i = 0; i < TEST_MESSAGES; i++) {
				try {
					Thread.sleep(Random.random().nextInt(25, 64));
				} catch (InterruptedException e) {
					System.out.println("Thread was interrupted.");
					break;
				}

				Message request = switch (i % 7) {
					case 0, 1 -> Message.pingRequest();
					case 2 -> Message.findNodeRequest(Id.random(), true, false, true);
					case 3 -> Message.announcePeerRequest(createPeerInfo(), Random.random().nextInt(1, Integer.MAX_VALUE), -1);
					case 4 -> Message.findPeerRequest(createPeerInfo(Random.random().nextInt(2, 8)), true, false, -1, 2);
					case 5 -> Message.storeValueRequest(createValue(), Random.random().nextInt(1, Integer.MAX_VALUE), Random.random().nextInt(1, 100));
					case 6 -> Message.findValueRequest(createValue().getId(), true, false, 0);
					default -> Message.message(Message.Type.REQUEST, Message.Method.UNKNOWN, 0x7FFF0123, null);
				};

				RpcCall call = new RpcCall(remote.getNodeInfo(), request);
				local.sendCall(call);
			}

			try {
				System.out.println("Waiting for pending messages to be processed...");
				Thread.sleep(2000);
			} catch (InterruptedException e) {
				System.out.println("Thread was interrupted.");
			}
		};

		TestNode node1 = new TestNode(localAddr, 8888);
		TestNode node2 = new TestNode(localAddr, 8889);

		Future.succeededFuture().compose(unused -> {
			Future<String> future1 = vertx.deployVerticle(node1);
			Future<String> future2 = vertx.deployVerticle(node2);
			return Future.all(future1, future2);
		}).compose(unused -> {
			Promise<Void> promise1 = Promise.promise();
			new Thread(() -> {
				testRoutine.accept(node1, node2);
				promise1.complete();
			}).start();

			Promise<Void> promise2 = Promise.promise();
			new Thread(() -> {
				testRoutine.accept(node2, node1);
				promise2.complete();
			}).start();

			return Future.all(promise1.future(), promise2.future());
		}).compose(unused -> {
			Future<Void> future1 = vertx.undeploy(node1.deploymentID());
			Future<Void> future2 = vertx.undeploy(node2.deploymentID());
			return Future.all(future1, future2);
		}).onComplete(context.succeeding(unused -> {
			System.out.println("Node 1 - " + node1);
			System.out.println("Node 2 - " + node2);

			context.verify(() -> {
				assertEquals(0, node1.sendFailed);
				assertEquals(TEST_MESSAGES * 2, node1.sentMessages);
				assertEquals(TEST_MESSAGES * 2, node1.receivedMessages);
				assertEquals(TEST_MESSAGES, node1.sentRequests);
				assertEquals(TEST_MESSAGES, node1.receivedResponses);
				assertEquals(TEST_MESSAGES, node1.receivedRequests);
				assertEquals(TEST_MESSAGES, node1.sentResponses);
				assertEquals(0, node1.sentErrors);
				assertEquals(0, node1.receivedErrors);
				assertEquals(0, node1.sentUnknowns);
				assertEquals(0, node1.timeoutCalls);
				assertEquals(0, node1.manualTimeouts);


				assertEquals(0, node2.sendFailed);
				assertEquals(TEST_MESSAGES * 2, node2.sentMessages);
				assertEquals(TEST_MESSAGES * 2, node2.receivedMessages);
				assertEquals(TEST_MESSAGES, node2.sentRequests);
				assertEquals(TEST_MESSAGES, node2.receivedResponses);
				assertEquals(TEST_MESSAGES, node2.receivedRequests);
				assertEquals(TEST_MESSAGES, node2.sentResponses);
				assertEquals(0, node2.sentErrors);
				assertEquals(0, node2.receivedErrors);
				assertEquals(0, node2.sentUnknowns);
				assertEquals(0, node2.timeoutCalls);
				assertEquals(0, node2.manualTimeouts);
			});

			context.completeNow();
		}));
	}

	@Test
	@Timeout(value = TEST_MESSAGES / 2, timeUnit = TimeUnit.SECONDS)
	public void testRandomUnknownMessages(Vertx vertx, VertxTestContext context) {
		//noinspection ExtractMethodRecommender
		final CyclicBarrier barrier = new CyclicBarrier(2);

		BiConsumer<TestNode, TestNode> testRoutine = (local, remote) -> {
			try {
				barrier.await();
			} catch (InterruptedException | BrokenBarrierException e) {
				System.out.println("Failed to wait for barrier: " + e.getMessage());
				return;
			}

			for (int i = 0; i < TEST_MESSAGES; i++) {
				try {
					Thread.sleep(Random.random().nextInt(25, 64));
				} catch (InterruptedException e) {
					System.out.println("Thread was interrupted.");
					break;
				}

				Message request = switch (i % 7) {
					case 1 -> Message.pingRequest();
					case 2 -> Message.findNodeRequest(Id.random(), true, false, true);
					case 3 -> Message.announcePeerRequest(createPeerInfo(), Random.random().nextInt(1, Integer.MAX_VALUE), 3);
					case 4 -> Message.findPeerRequest(createPeerInfo(Random.random().nextInt(2, 8)), true, false, 2, 1);
					case 5 -> Message.storeValueRequest(createValue(), Random.random().nextInt(1, Integer.MAX_VALUE), Random.random().nextInt(1, 100));
					case 6 -> Message.findValueRequest(createValue().getId(), true, false, 0);
					default -> Message.message(Message.Type.REQUEST, Message.Method.UNKNOWN, 0x7FFF0123, null);
				};

				RpcCall call = new RpcCall(remote.getNodeInfo(), request);
				local.sendCall(call);
			}

			try {
				System.out.println("Waiting for pending messages to be processed...");
				Thread.sleep(2000);
			} catch (InterruptedException e) {
				System.out.println("Thread was interrupted.");
			}
		};

		TestNode node1 = new TestNode(localAddr, 8888);
		TestNode node2 = new TestNode(localAddr, 8889);

		Future.succeededFuture().compose(unused -> {
			Future<String> future1 = vertx.deployVerticle(node1);
			Future<String> future2 = vertx.deployVerticle(node2);
			return Future.all(future1, future2);
		}).compose(unused -> {
			Promise<Void> promise1 = Promise.promise();
			new Thread(() -> {
				testRoutine.accept(node1, node2);
				promise1.complete();
			}).start();

			Promise<Void> promise2 = Promise.promise();
			new Thread(() -> {
				testRoutine.accept(node2, node1);
				promise2.complete();
			}).start();

			return Future.all(promise1.future(), promise2.future());
		}).compose(unused -> {
			Future<Void> future1 = vertx.undeploy(node1.deploymentID());
			Future<Void> future2 = vertx.undeploy(node2.deploymentID());
			return Future.all(future1, future2);
		}).onComplete(context.succeeding(unused -> {
			System.out.println("Node 1 - " + node1);
			System.out.println("Node 2 - " + node2);

			int totalUnknowns = (TEST_MESSAGES + 6) / 7;

			context.verify(() -> {
				assertEquals(0, node1.sendFailed);
				assertEquals(TEST_MESSAGES * 2, node1.sentMessages);
				assertEquals(TEST_MESSAGES * 2, node1.receivedMessages);
				assertEquals(TEST_MESSAGES, node1.sentRequests);
				assertEquals(TEST_MESSAGES - totalUnknowns, node1.receivedResponses);
				assertEquals(TEST_MESSAGES, node1.receivedRequests);
				assertEquals(TEST_MESSAGES - totalUnknowns, node1.sentResponses);
				assertEquals(totalUnknowns, node1.sentErrors);
				assertEquals(totalUnknowns, node1.receivedErrors);
				assertEquals(totalUnknowns * 2, node1.sentUnknowns);
				assertEquals(0, node1.timeoutCalls);
				assertEquals(0, node1.manualTimeouts);


				assertEquals(0, node2.sendFailed);
				assertEquals(TEST_MESSAGES * 2, node2.sentMessages);
				assertEquals(TEST_MESSAGES * 2, node2.receivedMessages);
				assertEquals(TEST_MESSAGES, node2.sentRequests);
				assertEquals(TEST_MESSAGES - totalUnknowns, node2.receivedResponses);
				assertEquals(TEST_MESSAGES, node2.receivedRequests);
				assertEquals(TEST_MESSAGES - totalUnknowns, node2.sentResponses);
				assertEquals(totalUnknowns, node2.sentErrors);
				assertEquals(totalUnknowns, node2.receivedErrors);
				assertEquals(totalUnknowns * 2, node2.sentUnknowns);
				assertEquals(0, node2.timeoutCalls);
				assertEquals(0, node2.manualTimeouts);
			});

			context.completeNow();
		}));
	}

	@Test
	@Timeout(value = TEST_MESSAGES / 2, timeUnit = TimeUnit.SECONDS)
	public void testAbnormalMessages(Vertx vertx, VertxTestContext context) {
		//noinspection ExtractMethodRecommender
		final CyclicBarrier barrier = new CyclicBarrier(2);

		BiConsumer<TestNode, TestNode> testRoutine = (local, remote) -> {
			try {
				barrier.await();
			} catch (InterruptedException | BrokenBarrierException e) {
				System.out.println("Failed to wait for barrier: " + e.getMessage());
				return;
			}

			for (int i = 0; i < TEST_MESSAGES; i++) {
				try {
					Thread.sleep(Random.random().nextInt(25, 64));
				} catch (InterruptedException e) {
					System.out.println("Thread was interrupted.");
					break;
				}

				Message request = switch (i % 7) {
					case 0, 1 -> Message.pingRequest();
					case 2 -> Message.findNodeRequest(Id.random(), true, false, true);
					case 3 -> Message.announcePeerRequest(createPeerInfo(), Random.random().nextInt(1, Integer.MAX_VALUE), -1);
					case 4 -> Message.findPeerRequest(createPeerInfo(Random.random().nextInt(2, 8)), true, false, 0, 1);
					case 5 -> Message.storeValueRequest(createValue(), Random.random().nextInt(1, Integer.MAX_VALUE), Random.random().nextInt(1, 100));
					case 6 -> Message.findValueRequest(createValue().getId(), true, false, 0);
					default -> Message.message(Message.Type.REQUEST, Message.Method.UNKNOWN, 0x7FFF0123, null);
				};

				RpcCall call = new RpcCall(remote.getNodeInfo(), request);
				local.sendCall(call);
			}

			try {
				System.out.println("Waiting for pending timeout messages to be processed...");
				Thread.sleep(RpcServer.RPC_CALL_TIMEOUT_MAX + 5000);
			} catch (InterruptedException e) {
				System.out.println("Thread was interrupted.");
			}
		};

		TestNode node1 = new TestNode(localAddr, 8888);
		TestNode node2 = new TestNode(localAddr, 8889);

		node1.setSimulateAbnormal(true);
		node2.setSimulateAbnormal(true);

		Future.succeededFuture().compose(unused -> {
			Future<String> future1 = vertx.deployVerticle(node1);
			Future<String> future2 = vertx.deployVerticle(node2);
			return Future.all(future1, future2);
		}).compose(unused -> {
			Promise<Void> promise1 = Promise.promise();
			new Thread(() -> {
				testRoutine.accept(node1, node2);
				promise1.complete();
			}).start();

			Promise<Void> promise2 = Promise.promise();
			new Thread(() -> {
				testRoutine.accept(node2, node1);
				promise2.complete();
			}).start();

			return Future.all(promise1.future(), promise2.future());
		}).compose(unused -> {
			Future<Void> future1 = vertx.undeploy(node1.deploymentID());
			Future<Void> future2 = vertx.undeploy(node2.deploymentID());
			return Future.all(future1, future2);
		}).onComplete(context.succeeding(unused -> {
			System.out.println("Node 1 - " + node1);
			System.out.println("Node 2 - " + node2);

			context.verify(() -> {
				assertEquals(0, node1.sendFailed);
				assertEquals(TEST_MESSAGES * 2 - node1.manualTimeouts, node1.sentMessages);
				assertEquals(TEST_MESSAGES * 2 - node2.manualTimeouts - node2.sentUnknowns, node1.receivedMessages);
				assertEquals(TEST_MESSAGES, node1.sentRequests);
				assertEquals(TEST_MESSAGES - node2.sentErrors - node2.manualTimeouts - node2.sentUnknowns, node1.receivedResponses);
				assertEquals(TEST_MESSAGES, node1.receivedRequests);
				assertEquals(TEST_MESSAGES - node1.sentErrors - node1.manualTimeouts, node1.sentResponses);
				assertEquals(node2.sentErrors, node1.receivedErrors);
				assertEquals(node2.manualTimeouts, node1.timeoutCalls);

				assertEquals(0, node2.sendFailed);
				assertEquals(TEST_MESSAGES * 2 - node2.manualTimeouts, node2.sentMessages);
				assertEquals(TEST_MESSAGES * 2 - node1.manualTimeouts - node1.sentUnknowns, node2.receivedMessages);
				assertEquals(TEST_MESSAGES, node2.sentRequests);
				assertEquals(TEST_MESSAGES - node1.sentErrors - node1.manualTimeouts - node1.sentUnknowns, node2.receivedResponses);
				assertEquals(TEST_MESSAGES, node2.receivedRequests);
				assertEquals(TEST_MESSAGES - node2.sentErrors - node2.manualTimeouts, node2.sentResponses);
				assertEquals(node1.sentErrors, node2.receivedErrors);
				assertEquals(node1.manualTimeouts, node2.timeoutCalls);
			});

			context.completeNow();
		}));
	}

	/**
	 * Every reply tells the requester where its request came from, and the requester takes the report
	 * only from a reply it can vouch for - both halves of how a node learns its own public endpoint.
	 * On one host there is no NAT, so the endpoint reported is the one the requester binds.
	 */
	@Test
	@Timeout(value = 30, timeUnit = TimeUnit.SECONDS)
	public void testRepliesReportTheRequestersEndpoint(Vertx vertx, VertxTestContext context) {
		TestNode node1 = new TestNode(localAddr, 8890);
		TestNode node2 = new TestNode(localAddr, 8891);
		List<InetSocketAddress[]> reports = new CopyOnWriteArrayList<>();

		Future.all(vertx.deployVerticle(node1), vertx.deployVerticle(node2)).compose(unused -> {
			node1.rpcServer.setObservedEndpointHandler((reporter, observed) ->
					reports.add(new InetSocketAddress[] { reporter, observed }));

			// A response, and an error: node2 answers an unknown method with one.
			node1.sendCall(new RpcCall(node2.getNodeInfo(), Message.pingRequest()));
			node1.sendCall(new RpcCall(node2.getNodeInfo(),
					Message.message(Message.Type.REQUEST, Message.Method.UNKNOWN, 0x7FFF0123, null)));

			Promise<Void> settled = Promise.promise();
			vertx.setTimer(1500, id -> settled.complete());
			return settled.future();
		}).onComplete(context.succeeding(unused -> {
			context.verify(() -> {
				assertEquals(2, reports.size(), "one report per reply, the error included");
				for (InetSocketAddress[] report : reports) {
					assertEquals(new InetSocketAddress(localAddr, 8891), report[0], "the reporter is the node that replied");
					assertEquals(new InetSocketAddress(localAddr, 8890), report[1], "and it saw us where we are");
				}
			});

			Future.all(vertx.undeploy(node1.deploymentID()), vertx.undeploy(node2.deploymentID()))
					.onComplete(ar -> context.completeNow());
		}));
	}

	/**
	 * A reply that fails the checks - here, one answering with the wrong method - is misbehavior, and its
	 * report of our endpoint is not taken.
	 */
	@Test
	@Timeout(value = 30, timeUnit = TimeUnit.SECONDS)
	public void testMisbehavingRepliesReportNothing(Vertx vertx, VertxTestContext context) {
		TestNode node1 = new TestNode(localAddr, 8892);
		TestNode node2 = new TestNode(localAddr, 8893);
		node2.setSimulateWrongMethod(true);
		AtomicInteger reports = new AtomicInteger();

		Future.all(vertx.deployVerticle(node1), vertx.deployVerticle(node2)).compose(unused -> {
			node1.rpcServer.setObservedEndpointHandler((reporter, observed) -> reports.incrementAndGet());
			for (int i = 0; i < 5; i++)
				node1.sendCall(new RpcCall(node2.getNodeInfo(), Message.pingRequest()));

			Promise<Void> settled = Promise.promise();
			vertx.setTimer(1500, id -> settled.complete());
			return settled.future();
		}).onComplete(context.succeeding(unused -> {
			context.verify(() -> assertEquals(0, reports.get()));

			Future.all(vertx.undeploy(node1.deploymentID()), vertx.undeploy(node2.deploymentID()))
					.onComplete(ar -> context.completeNow());
		}));
	}

	@Test
	@Timeout(value = 30, timeUnit = TimeUnit.SECONDS)
	public void testWrongMethodResponseDoesNotLeakPendingCalls(Vertx vertx, VertxTestContext context) {
		final int CALLS = 50;
		final AtomicInteger errors = new AtomicInteger();

		TestNode node1 = new TestNode(localAddr, 8888);
		TestNode node2 = new TestNode(localAddr, 8889);
		// node2 always answers with a response whose method differs from the request.
		node2.setSimulateWrongMethod(true);

		Future.succeededFuture().compose(unused -> {
			Future<String> future1 = vertx.deployVerticle(node1);
			Future<String> future2 = vertx.deployVerticle(node2);
			return Future.all(future1, future2);
		}).compose(unused -> {
			Promise<Void> promise = Promise.promise();
			new Thread(() -> {
				for (int i = 0; i < CALLS; i++) {
					RpcCall call = new RpcCall(node2.getNodeInfo(), Message.pingRequest());
					call.addListener((c, previous, current) -> {
						if (current == RpcCall.State.ERROR)
							errors.incrementAndGet();
					});
					node1.sendCall(call);
					try {
						Thread.sleep(10);
					} catch (InterruptedException ignored) {
					}
				}

				// Wait well under RPC_CALL_TIMEOUT_MAX (10s): with the leak fixed, the wrong-method
				// calls are removed promptly; without the fix they would linger until timeout/shutdown.
				try {
					Thread.sleep(2000);
				} catch (InterruptedException ignored) {
				}
				promise.complete();
			}).start();
			return promise.future();
		}).onComplete(context.succeeding(unused -> {
			context.verify(() -> {
				assertEquals(CALLS, errors.get(), "Every wrong-method response should yield an ERROR state");
				assertFalse(node1.rpcServer.hasPendingCalls(),
						"Wrong-method responses must not leak entries in pendingCalls");
				assertEquals(0, node1.timeoutCalls, "Wrong-method calls must not be counted as timeouts");
			});

			Future.all(vertx.undeploy(node1.deploymentID()), vertx.undeploy(node2.deploymentID()))
					.onComplete(ar -> context.completeNow());
		}));
	}

	@Test
	public void testOutboundThrottling(Vertx vertx, VertxTestContext context) {
		//noinspection ExtractMethodRecommender
		final CyclicBarrier barrier = new CyclicBarrier(2);

		BiConsumer<TestNode, TestNode> testRoutine = (local, remote) -> {
			try {
				barrier.await();
			} catch (InterruptedException | BrokenBarrierException e) {
				System.out.println("Failed to wait for barrier: " + e.getMessage());
				return;
			}

			for (int i = 0; i < 150; i++) {
				Message request = switch (i % 7) {
					case 0, 1 -> Message.pingRequest();
					case 2 -> Message.findNodeRequest(Id.random(), true, false, true);
					case 3 -> Message.announcePeerRequest(createPeerInfo(), Random.random().nextInt(1, Integer.MAX_VALUE), 2);
					case 4 -> Message.findPeerRequest(createPeerInfo(Random.random().nextInt(2, 8)), true, false, 2, 0);
					case 5 -> Message.storeValueRequest(createValue(), Random.random().nextInt(1, Integer.MAX_VALUE), Random.random().nextInt(1, 100));
					case 6 -> Message.findValueRequest(createValue().getId(), true, false, 0);
					default -> Message.message(Message.Type.REQUEST, Message.Method.UNKNOWN, 0x7FFF0123, null);
				};

				RpcCall call = new RpcCall(remote.getNodeInfo(), request);
				local.sendCall(call);
			}

			try {
				System.out.println("Waiting for pending timeout messages to be processed...");
				Thread.sleep(2000);
			} catch (InterruptedException e) {
				System.out.println("Thread was interrupted.");
			}
		};

		TestNode node1 = new TestNode(localAddr, 8888);
		TestNode node2 = new TestNode(localAddr, 8889);

		Future.succeededFuture().compose(unused -> {
			Future<String> future1 = vertx.deployVerticle(node1);
			Future<String> future2 = vertx.deployVerticle(node2);
			return Future.all(future1, future2);
		}).compose(unused -> {
			Promise<Void> promise1 = Promise.promise();
			new Thread(() -> {
				testRoutine.accept(node1, node2);
				promise1.complete();
			}).start();

			Promise<Void> promise2 = Promise.promise();
			new Thread(() -> {
				testRoutine.accept(node2, node1);
				promise2.complete();
			}).start();

			return Future.all(promise1.future(), promise2.future());
		}).compose(unused -> {
			Future<Void> future1 = vertx.undeploy(node1.deploymentID());
			Future<Void> future2 = vertx.undeploy(node2.deploymentID());
			return Future.all(future1, future2);
		}).onComplete(context.succeeding(unused -> {
			System.out.println("Node 1 - " + node1);
			System.out.println("Node 2 - " + node2);

			context.verify(() -> {
				// ????
				assertEquals(0, node1.sendFailed);
				assertEquals(0, node2.sendFailed);
			});

			context.completeNow();
		}));
	}

	// ---------------------------------------------------------------------------------------------
	// Reachability. RpcServer.unanswered() is the rule that decides the local socket has gone deaf,
	// which in turn gates the node's self-initiated background traffic. Timings are expressed as
	// "long ago" and "a moment ago" rather than against REACHABILITY_TIMEOUT itself, so these stay
	// meaningful if that interval is ever retuned.
	// ---------------------------------------------------------------------------------------------

	private static final long NOW = 1_700_000_000_000L;
	private static final long LONG_AGO = NOW - 10 * 60 * 1000;      // well past any plausible timeout
	private static final long A_MOMENT_AGO = NOW - 1000;            // well inside it

	@Test
	void testUnansweredWhenARequestGotNoReply() {
		assertTrue(RpcServer.unanswered(NOW, LONG_AGO, LONG_AGO + 1000));
	}

	/**
	 * The case the old rule got wrong. A node whose network never worked has no earlier packet to
	 * compare against, and used to report itself reachable forever - while being the node whose
	 * background traffic is the most futile.
	 */
	@Test
	void testUnansweredWhenNothingWasEverReceived() {
		long startup = LONG_AGO;
		assertTrue(RpcServer.unanswered(NOW, startup, startup + 1),
				"a node that has only ever sent must be able to conclude it is deaf");
	}

	@Test
	void testAnsweredWhenNothingWasEverSent() {
		assertFalse(RpcServer.unanswered(NOW, LONG_AGO, 0),
				"no traffic, no verdict: silence proves nothing if we never asked");
	}

	/**
	 * An idle node, not a deaf one: our last request predates the last packet that arrived, so it was
	 * answered and the quiet since is just quiet.
	 */
	@Test
	void testAnsweredWhenTheLastRequestPredatesTheLastPacket() {
		assertFalse(RpcServer.unanswered(NOW, LONG_AGO, LONG_AGO - 1000));
	}

	@Test
	void testAnsweredWhileStillWithinTheTimeout() {
		assertFalse(RpcServer.unanswered(NOW, A_MOMENT_AGO, A_MOMENT_AGO + 1),
				"an outstanding request is not yet an unanswered one");
	}

	/**
	 * A call outstanding when the socket closes must be driven to a terminal state, not dropped.
	 * <p>
	 * Its timeout timer belongs to the verticle context, which Vert.x tears down on undeploy, so nothing
	 * else will ever finish it. Callers wait on these calls through a listener - {@code DHT.doBootstrap}
	 * waits on one per configured bootstrap server - and a future that never settles there leaves the
	 * bootstrap's in-progress flag set, which blocks every later bootstrap for the life of the node.
	 * </p>
	 */
	/**
	 * A peer named by hostname is still the peer we sent to.
	 * <p>
	 * A {@code NodeInfo} built from a name keeps the name, and a response arrives carrying a literal, so
	 * matching the two with {@code SocketAddress.equals} - which compares the host, not the address -
	 * answered false for one endpoint. The response was then dropped as an inconsistent source, the call ran
	 * to timeout, and the peer was reported and demoted for answering from the address we sent to. A
	 * bootstrap given by name is the ordinary way to configure one, so this was the ordinary case.
	 * </p>
	 */
	@Test
	@Timeout(value = 30, timeUnit = TimeUnit.SECONDS)
	void testResponseFromAHostNamedPeerIsMatched(Vertx vertx, VertxTestContext context) throws Exception {
		// The name has to reach the loopback the responder is bound to, or the test proves nothing.
		assumeTrue("127.0.0.1".equals(InetAddress.getByName("localhost").getHostAddress()),
				"localhost does not resolve to 127.0.0.1 on this host");

		Context vertxContext = vertx.getOrCreateContext();
		CryptoIdentity responderIdentity = new CryptoIdentity();

		RpcServer caller = new RpcServer(new TestKadContext(vertxContext, new CryptoIdentity(), Network.IPv4)
				.setDeveloperMode(false), "127.0.0.1", 39207,
				Blacklist.empty(), true, null);
		RpcServer responder = new RpcServer(new TestKadContext(vertxContext, responderIdentity, Network.IPv4)
				.setDeveloperMode(false), "127.0.0.1", 39208,
				Blacklist.empty(), true, null);
		responder.setMessageHandler(message -> {
			if (message.isRequest())
				responder.sendMessage(Message.pingResponse(message.getTxid())
						.setRemote(message.getId(), message.getRemoteAddress()));
		});

		// The peer named rather than addressed - the only difference from every other call in this file.
		RpcCall call = new RpcCall(NodeInfo.of(responderIdentity.getId(), "localhost", 39208),
				Message.pingRequest());
		Promise<RpcCall.State> ended = Promise.promise();
		call.addListener(new RpcCallListener() {
			@Override
			public void onStateChange(RpcCall c, RpcCall.State previous, RpcCall.State state) {
				if (state.isFinal())
					ended.tryComplete(state);
			}
		});

		vertxContext.runOnContext(unused -> responder.start()
				.compose(v -> caller.start())
				.compose(v -> caller.sendCall(call))
				.onFailure(context::failNow));

		ended.future().onComplete(context.succeeding(state -> {
			context.verify(() -> assertEquals(RpcCall.State.RESPONDED, state,
					"the answer from a peer we named rather than addressed was not matched to its call"));
			Future.all(caller.stop(), responder.stop()).onComplete(ar -> context.completeNow());
		}));
	}

	@Test
	@Timeout(value = 30, timeUnit = TimeUnit.SECONDS)
	void testStopCancelsPendingCalls(Vertx vertx, VertxTestContext context) {
		Context vertxContext = vertx.getOrCreateContext();
		KadContext kadContext = new TestKadContext(vertxContext, new CryptoIdentity(), Network.IPv4)
				.setDeveloperMode(false);
		RpcServer server = new RpcServer(kadContext, "127.0.0.1", 39201, Blacklist.empty(), true, null);

		// A real key, not Id.random(): the request is encrypted to the target id, so random bytes are
		// only sometimes a decodable public key and the test would fail at random.
		// Nothing is listening there, so the call is sent and then simply sits in pendingCalls.
		Id target = new CryptoIdentity().getId();
		RpcCall call = new RpcCall(NodeInfo.of(target, "127.0.0.1", 39299), Message.pingRequest());
		Promise<RpcCall.State> ended = Promise.promise();
		call.addListener(new RpcCallListener() {
			@Override
			public void onStateChange(RpcCall c, RpcCall.State previous, RpcCall.State state) {
				if (state.isFinal())
					ended.tryComplete(state);
			}
		});

		vertxContext.runOnContext(unused -> server.start()
				.compose(v -> server.sendCall(call))
				.compose(v -> server.stop())
				.onFailure(context::failNow));

		ended.future().onComplete(context.succeeding(state -> {
			context.verify(() -> assertEquals(RpcCall.State.CANCELED, state,
					"stopping the server must cancel what it had outstanding"));
			context.completeNow();
		}));
	}

	/**
	 * The active-call table is sized from the configuration rather than fixed.
	 * <p>
	 * A running task holds up to {@code alpha} calls in flight and the manager runs up to
	 * {@code concurrentTasks} of them, so a ceiling below that product is one the node cannot reach its own
	 * configured concurrency under - and {@code sendCall} rejects rather than queues, so the rejection
	 * reaches the task as an error and a candidate is retired without ever having been asked.
	 * </p>
	 */
	@Test
	void testActiveCallCeilingFollowsTheConfiguredConcurrency(Vertx vertx) {
		Context vertxContext = vertx.getOrCreateContext();
		Identity identity = new CryptoIdentity();

		// Default settings: the task budget is a small fraction of the floor, and the floor is what leaves
		// room for the calls no task accounts for - the bootstrap fan-out, the periodic random ping, and
		// the unsolicited ping for an id we have not seen, which inbound traffic drives rather than
		// configuration.
		KadContext defaults = new TestKadContext(vertxContext, identity, Network.IPv4);
		RpcServer ordinary = new RpcServer(defaults, "127.0.0.1", 39202, Blacklist.empty(), false, null);
		assertEquals(1024, ordinary.maxActiveCalls, "the floor should hold at ordinary settings");

		// Super-node settings, where the product is what binds.
		KadContext busy = new TestKadContext(vertxContext, identity, Network.IPv4)
				.setAlpha(4).setConcurrentTasks(2048);
		RpcServer supernode = new RpcServer(busy, "127.0.0.1", 39203, Blacklist.empty(), false, null);
		assertEquals(8192, supernode.maxActiveCalls, "the table should follow concurrentTasks x alpha");
	}
}
