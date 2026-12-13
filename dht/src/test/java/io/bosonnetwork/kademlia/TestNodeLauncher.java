package io.bosonnetwork.kademlia;

import java.io.InputStream;
import java.net.Inet4Address;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;

import io.vertx.core.Vertx;
import io.vertx.core.VertxOptions;

import io.bosonnetwork.ConnectionStatusListener;
import io.bosonnetwork.Node;
import io.bosonnetwork.NodeConfiguration;
import io.bosonnetwork.crypto.Signature;
import io.bosonnetwork.json.Json;
import io.bosonnetwork.utils.AddressUtils;

public class TestNodeLauncher {
	private static final Path dataPath = Path.of(System.getProperty("java.io.tmpdir"), "boson", "KademliaNode");
	private static Vertx vertx;
	private static Signature.KeyPair nodeKey;
	private static Node node;

	private static NodeConfiguration loadConfiguration() throws Exception {
		try (InputStream s = TestNodeLauncher.class.getResourceAsStream("/testNode.yaml")) {
			Map<String, Object> map = Json.yamlMapper().readValue(s, Json.mapType());
			// fix the host
			if (map.containsKey("host4"))
				map.put("host4", Objects.requireNonNull(AddressUtils.getDefaultNetworkAddress(Inet4Address.class)).getHostAddress());

			// fix the dataDir
			map.put("dataDir", dataPath.toAbsolutePath().toString());

			// Through the builder rather than NodeConfiguration.fromMap: the static factory takes its
			// Vert.x instance from the calling context, and this runs on the main thread.
			return NodeConfiguration.builder().vertx(vertx).fromMap(map).build();
		} catch (Exception e) {
			System.err.println("Failed to load configuration file: " + e.getMessage());
			throw e;
		}
	}

	public static void main(String[] args) {
		Runtime.getRuntime().addShutdownHook(new Thread(() -> {
			if (node != null) {
				System.out.println("Shutting down the Boson Kademlia node ...");
				node.stop().thenRun(() ->
						System.out.println("Boson node stopped.")
				).join();

				// Cannot chain vertx.close() to the above future because closing Vert.x will terminate its event loop,
				// preventing any pending future handlers from executing.
				System.out.print("Shutting down Vert.x gracefully...");
				vertx.close().toCompletionStage().toCompletableFuture().join();
				System.out.println("Done!");
			}
		}));

		vertx = Vertx.vertx(new VertxOptions()
				.setWorkerPoolSize(4)
				.setEventLoopPoolSize(4)
				.setPreferNativeTransport(true));

		try {
			NodeConfiguration config = loadConfiguration();
			node = Node.kadNode(config);
			node.addConnectionStatusListener(new ConnectionStatusListener() {
				@Override
				public void connected() {
					System.out.println("Kademlia node is connected");
				}

				@Override
				public void disconnected() {
					System.out.println("Kademlia node is disconnected");
				}
			});

			System.out.println("Starting the Boson Kademlia node ...");
			node.start().thenRun(() -> {
				System.out.printf("Started the Boson Kademlia node %s at %s:%d\n",
						node.getId(), config.listen().host4(), config.listen().port());
			}).join();
		} catch (Exception e) {
			e.printStackTrace(System.err);
			vertx.close();
		}
	}
}