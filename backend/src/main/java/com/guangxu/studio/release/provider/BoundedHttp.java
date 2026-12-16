package com.guangxu.studio.release.provider;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class BoundedHttp {
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(7))
        .followRedirects(HttpClient.Redirect.NEVER).build();

    <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodySubscriber<T> success, T empty, long limit, Duration timeout)
            throws IOException, InterruptedException {
        var future = client.sendAsync(request, info -> info.statusCode() == 200
            ? new Limited<>(success, limit) : HttpResponse.BodySubscribers.replacing(empty));
        try {
            return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException | TimeoutException failure) {
            future.cancel(true);
            throw new IOException("Provider transport did not complete");
        } catch (InterruptedException interrupted) {
            future.cancel(true);
            throw interrupted;
        }
    }

    private static final class Limited<T> implements HttpResponse.BodySubscriber<T> {
        private final HttpResponse.BodySubscriber<T> downstream;
        private long remaining;
        private Flow.Subscription subscription;

        private Limited(HttpResponse.BodySubscriber<T> downstream, long limit) {
            this.downstream = downstream;
            this.remaining = limit;
        }

        @Override public CompletionStage<T> getBody() { return downstream.getBody(); }

        @Override public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            downstream.onSubscribe(subscription);
        }

        @Override public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) remaining -= buffer.remaining();
            if (remaining < 0) {
                subscription.cancel();
                downstream.onError(new IOException("Provider response exceeded size limit"));
            } else {
                downstream.onNext(buffers);
            }
        }

        @Override public void onError(Throwable failure) { downstream.onError(failure); }
        @Override public void onComplete() { downstream.onComplete(); }
    }
}
