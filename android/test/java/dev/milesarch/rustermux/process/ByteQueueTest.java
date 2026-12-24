package dev.milesarch.rustermux.process;

import junit.framework.TestCase;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public class ByteQueueTest extends TestCase {

	private static void assertArrayEquals(byte[] expected, byte[] actual) {
		if (expected.length != actual.length) {
			fail("Difference array length");
		}
		for (int i = 0; i < expected.length; i++) {
			if (expected[i] != actual[i]) {
				fail("Inequals at index=" + i + ", expected=" + (int) expected[i] + ", actual=" + (int) actual[i]);
			}
		}
	}

	public void testCompleteWrites() throws Exception {
		ByteQueue q = new ByteQueue(10);
		assertTrue(q.write(new byte[]{1, 2, 3}, 0, 3));

		byte[] arr = new byte[10];
		assertEquals(3, q.read(arr, true));
		assertArrayEquals(new byte[]{1, 2, 3}, new byte[]{arr[0], arr[1], arr[2]});

		assertTrue(q.write(new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10}, 0, 10));
		assertEquals(10, q.read(arr, true));
		assertArrayEquals(new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10}, arr);
	}

	public void testQueueWraparound() throws Exception {
		ByteQueue q = new ByteQueue(10);

		byte[] origArray = new byte[]{1, 2, 3, 4, 5, 6};
		byte[] readArray = new byte[origArray.length];
		for (int i = 0; i < 20; i++) {
			q.write(origArray, 0, origArray.length);
			assertEquals(origArray.length, q.read(readArray, true));
			assertArrayEquals(origArray, readArray);
		}
	}

	public void testWriteNotesClosing() throws Exception {
		ByteQueue q = new ByteQueue(10);
		q.close();
		assertFalse(q.write(new byte[]{1, 2, 3}, 0, 3));
	}

	public void testCloseDrainsTailAndRejectsLaterWrites() {
		ByteQueue queue = new ByteQueue(4);
		assertTrue(queue.write(new byte[]{1, 2, 3}, 0, 3));
		assertEquals(2, queue.read(new byte[2], false));
		assertTrue(queue.write(new byte[]{4, 5, 6}, 0, 3));

		byte[] tail = new byte[4];
		assertEquals(4, queue.closeAndRead(tail));
		assertArrayEquals(new byte[]{3, 4, 5, 6}, tail);
		assertFalse(queue.write(new byte[]{7}, 0, 1));
		assertEquals(-1, queue.read(tail, false));
	}

	public void testReadNonBlocking() throws Exception {
		ByteQueue q = new ByteQueue(10);
		assertEquals(0, q.read(new byte[128], false));
	}

	public void testNonBlockingWriteIsWholeOrNothing() {
		ByteQueue queue = new ByteQueue(4);
		assertTrue(queue.tryWrite(new byte[]{1, 2, 3}, 0, 3));
		assertFalse(queue.tryWrite(new byte[]{4, 5}, 0, 2));
		byte[] read = new byte[3];
		assertEquals(3, queue.read(read, false));
		assertArrayEquals(new byte[]{1, 2, 3}, read);
		assertTrue(queue.tryWrite(new byte[]{4, 5}, 0, 2));
	}

	public void testCloseReleasesFullProducerAndPreservesTail() throws Exception {
		ByteQueue queue = new ByteQueue(2);
		assertTrue(queue.write(new byte[]{1, 2}, 0, 2));
		AtomicBoolean result = new AtomicBoolean(true);
		CountDownLatch started = new CountDownLatch(1);
		Thread producer = new Thread(() -> {
			started.countDown();
			result.set(queue.write(new byte[]{3}, 0, 1));
		});
		producer.setDaemon(true);
		producer.start();
		assertTrue(started.await(1, TimeUnit.SECONDS));
		queue.close();
		producer.join(1000);
		assertFalse(producer.isAlive());
		assertFalse(result.get());
		byte[] tail = new byte[2];
		assertEquals(2, queue.read(tail, false));
		assertArrayEquals(new byte[]{1, 2}, tail);
	}

	public void testInterruptedReadRestoresInterrupt() {
		ByteQueue queue = new ByteQueue(2);
		Thread.currentThread().interrupt();
		try {
			assertEquals(-1, queue.read(new byte[1], true));
			assertTrue(Thread.currentThread().isInterrupted());
		} finally {
			Thread.interrupted();
		}
	}

}
