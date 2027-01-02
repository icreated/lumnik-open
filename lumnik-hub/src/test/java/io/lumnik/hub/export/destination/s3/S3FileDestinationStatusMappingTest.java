package io.lumnik.hub.export.destination.s3;

import io.lumnik.hub.export.destination.FileDestinationCollisionException;
import io.lumnik.hub.connector.secret.SecretRefs;
import io.lumnik.hub.outbound.OutboundRefusedException;
import io.lumnik.hub.export.destination.FileDestinationException;
import io.lumnik.hub.export.destination.FileDestinationException.Fault;
import io.lumnik.hub.export.destination.PublishedArtifact;
import io.lumnik.hub.testsupport.TestOutbound;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.ChecksumAlgorithm;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;
import software.amazon.awssdk.services.s3.model.UploadPartResponse;

import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.SocketException;
import java.security.cert.CertificateException;
import javax.net.ssl.SSLHandshakeException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The status mapping and the request shapes, without a store: a hand-written {@link S3Client}
 * proxy answers each call from a per-test script. What MinIO cannot show directly — that every
 * one of the three multipart calls carries its SHA-256 — is asserted here on the requests
 * themselves.
 */
class S3FileDestinationStatusMappingTest {

    static final int PART = S3UploadStream.MIN_PART_SIZE;

    /** Records every request; {@code answer} maps a request to its response, or throws. */
    static final class StubS3 {
        final List<Object> requests = new ArrayList<>();
        Function<Object, Object> answer = request -> null;

        S3Client client() {
            InvocationHandler handler = (proxy, method, args) -> {
                if (method.isDefault() && args != null && args.length >= 1 && args[0] instanceof Consumer<?>)
                    return InvocationHandler.invokeDefault(proxy, method, args);
                return switch (method.getName()) {
                    case "close" -> null;
                    case "serviceName" -> "s3";
                    default -> {
                        requests.add(args[0]);
                        yield answer.apply(args[0]);
                    }
                };
            };
            return (S3Client) Proxy.newProxyInstance(
                S3Client.class.getClassLoader(), new Class<?>[]{S3Client.class}, handler);
        }

        <T> List<T> of(Class<T> type) {
            return requests.stream().filter(type::isInstance).map(type::cast).toList();
        }
    }

    static S3Exception status(int status, String code) {
        return (S3Exception) S3Exception.builder().statusCode(status)
            .awsErrorDetails(AwsErrorDetails.builder().errorCode(code).build()).build();
    }

    /** Answers every write successfully except the commit call, which throws {@code failure}. */
    static Function<Object, Object> commitFailsWith(RuntimeException failure) {
        return request -> {
            if (request instanceof CreateMultipartUploadRequest)
                return CreateMultipartUploadResponse.builder().uploadId("up-1").build();
            if (request instanceof UploadPartRequest u)
                return UploadPartResponse.builder().eTag("etag-" + u.partNumber()).build();
            if (request instanceof PutObjectRequest || request instanceof CompleteMultipartUploadRequest)
                throw failure;
            if (request instanceof AbortMultipartUploadRequest)
                return AbortMultipartUploadResponse.builder().build();
            if (request instanceof HeadObjectRequest) return HeadObjectResponse.builder().build(); // another's object
            return null;
        };
    }

    /** #2898: every way an answer is lost once the object is there, and the object then read back is this run's. */
    static List<Arguments> answersLost() {
        return List.of(
            Arguments.of("the client tried again by itself", status(412, "PreconditionFailed")),
            Arguments.of("the store knows the completed upload no more", status(404, "NoSuchUpload")),
            Arguments.of("the store gave up on its answer", status(503, "SlowDown")),
            Arguments.of("the connection dropped", new UncheckedIOException(new SocketException("reset"))),
            Arguments.of("no answer in time", SdkClientException.create("timeout")));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("answersLost")
    void an_object_carrying_this_uploads_mark_is_delivered(String how, RuntimeException failure) throws Exception {
        for (int size : new int[] {3, PART + 1}) {
            var stub = new StubS3();
            stub.answer = request -> request instanceof HeadObjectRequest
                ? HeadObjectResponse.builder().eTag("etag-there").versionId("v-there").metadata(sent(stub)).build()
                : commitFailsWith(failure).apply(request);
            var destination = new S3FileDestination(stub.client(), "b", "k", PART);
            destination.open().write(new byte[size]);

            PublishedArtifact receipt = destination.commit();

            assertThat(receipt).isEqualTo(new PublishedArtifact("s3", "s3://b/k", "v-there", "etag-there"));
            assertThat(stub.of(AbortMultipartUploadRequest.class)).as("nothing is left to abort").isEmpty();
        }
    }

    /** The metadata the last write of the object's own carried. */
    private static Map<String, String> sent(StubS3 stub) {
        List<PutObjectRequest> put = stub.of(PutObjectRequest.class);
        return put.isEmpty() ? stub.of(CreateMultipartUploadRequest.class).getLast().metadata() : put.getLast().metadata();
    }

    /** Two uploads of the same bytes never carry the same mark. */
    @Test
    void each_upload_has_a_mark_of_its_own() throws Exception {
        var marks = new HashSet<Map<String, String>>();
        for (int size : new int[] {3, 3, PART + 1, PART + 1}) {
            var stub = new StubS3();
            stub.answer = commitFailsWith(status(412, "PreconditionFailed"));
            var destination = new S3FileDestination(stub.client(), "b", "k", PART);
            destination.open().write(new byte[size]);
            assertThatThrownBy(destination::commit).isInstanceOf(FileDestinationCollisionException.class)
                .hasMessageContaining("refusing to overwrite");
            marks.add(Map.copyOf(sent(stub)));
        }
        assertThat(marks).hasSize(4);
    }

    /** Not allowed to read the object back, or no answer, or gone since: the collision says it may be this run's. */
    @ParameterizedTest
    @ValueSource(ints = {403, 404, 503, 0})
    void an_object_that_cannot_be_read_back_may_be_this_runs_own(int head) throws Exception {
        var stub = new StubS3();
        stub.answer = request -> {
            if (!(request instanceof HeadObjectRequest)) return commitFailsWith(status(412, "PreconditionFailed")).apply(request);
            throw head == 0 ? SdkClientException.create("timeout") : status(head, null);
        };
        var destination = new S3FileDestination(stub.client(), "b", "k", PART);
        destination.open().write(1);

        assertThatThrownBy(destination::commit).isInstanceOf(FileDestinationCollisionException.class)
            .hasMessageContaining("already exists").hasMessageContaining("it may be this run's own file");
    }

    /** The last part did not leave: the object was never asked for, and a store that does not answer is not asked again. */
    @Test
    void a_part_that_fails_reads_nothing_back() throws Exception {
        var stub = new StubS3();
        stub.answer = request -> {
            if (request instanceof UploadPartRequest u && u.partNumber() == 2) throw SdkClientException.create("timeout");
            return commitFailsWith(status(500, "never reached")).apply(request);
        };
        var destination = new S3FileDestination(stub.client(), "b", "k", PART);
        destination.open().write(new byte[PART + 1]);

        assertThatThrownBy(destination::commit).isInstanceOf(FileDestinationException.class)
            .isNotInstanceOf(FileDestinationCollisionException.class);
        assertThat(stub.of(HeadObjectRequest.class)).isEmpty();
    }

    /** A refusal is an answer: nothing was written, and nothing is read back. */
    @Test
    void a_refused_write_reads_nothing_back() throws Exception {
        var stub = new StubS3();
        stub.answer = commitFailsWith(status(403, "AccessDenied"));
        var destination = new S3FileDestination(stub.client(), "b", "k", PART);
        destination.open().write(1);

        assertThatThrownBy(destination::commit).isInstanceOf(FileDestinationException.class).hasMessageContaining("403");
        assertThat(stub.of(HeadObjectRequest.class)).isEmpty();
    }

    @Test
    void precheck_200_is_a_collision() {
        var stub = new StubS3();
        stub.answer = request -> HeadObjectResponse.builder().build();

        assertThatThrownBy(() -> S3FileDestinationFactory.precheck(stub.client(), "b", "k"))
            .isInstanceOf(FileDestinationCollisionException.class);
    }

    @ParameterizedTest
    @ValueSource(ints = {403, 404})
    void precheck_403_and_404_proceed(int status) {
        var stub = new StubS3();
        stub.answer = request -> { throw status(status, null); };

        S3FileDestinationFactory.precheck(stub.client(), "b", "k"); // must not throw
    }

    @Test
    void precheck_any_other_failure_is_an_ordinary_failure() {
        var stub = new StubS3();
        stub.answer = request -> { throw status(500, "InternalError"); };
        assertThatThrownBy(() -> S3FileDestinationFactory.precheck(stub.client(), "b", "k"))
            .isInstanceOf(FileDestinationException.class)
            .isNotInstanceOf(FileDestinationCollisionException.class)
            .hasMessageContaining("HTTP 500 InternalError");

        stub.answer = request -> { throw SdkClientException.create("connection refused"); };
        assertThatThrownBy(() -> S3FileDestinationFactory.precheck(stub.client(), "b", "k"))
            .isInstanceOf(FileDestinationException.class)
            .isNotInstanceOf(FileDestinationCollisionException.class);
    }

    @Test
    void single_part_412_at_commit_is_a_collision() throws Exception {
        var stub = new StubS3();
        stub.answer = commitFailsWith(status(412, "PreconditionFailed"));
        var destination = new S3FileDestination(stub.client(), "b", "k", PART);
        destination.open().write(new byte[]{1, 2, 3});

        assertThatThrownBy(destination::commit).isInstanceOf(FileDestinationCollisionException.class);

        PutObjectRequest put = stub.of(PutObjectRequest.class).get(0);
        assertThat(put.ifNoneMatch()).isEqualTo("*");
        assertThat(put.checksumSHA256()).isEqualTo("A5BYxvLAy0ksUzsKTRTvd8wPeKvMztUofYShogEc+4E=");
        assertThat(put.metadata()).containsEntry("lumnik-sha256",
            "039058c6f2c0cb492c533b0a4d14ef77cc0f78abccced5287d84a1a2011cfb81");
        assertThat(stub.of(AbortMultipartUploadRequest.class)).as("nothing was sent, nothing to abort").isEmpty();
    }

    @Test
    void single_part_409_at_commit_is_an_ordinary_failure() throws Exception {
        var stub = new StubS3();
        stub.answer = commitFailsWith(status(409, "ConditionalRequestConflict"));
        var destination = new S3FileDestination(stub.client(), "b", "k", PART);
        destination.open().write(1);

        assertThatThrownBy(destination::commit)
            .isInstanceOf(FileDestinationException.class)
            .isNotInstanceOf(FileDestinationCollisionException.class)
            .hasMessageContaining("HTTP 409 ConditionalRequestConflict");
    }

    @ParameterizedTest
    @ValueSource(ints = {412, 409})
    void multipart_commit_failure_aborts_and_carries_sha256_on_all_three_calls(int status) throws Exception {
        var stub = new StubS3();
        stub.answer = commitFailsWith(status(status, status == 412 ? "PreconditionFailed" : "ConditionalRequestConflict"));
        var destination = new S3FileDestination(stub.client(), "b", "k", PART);
        OutputStream out = destination.open();
        out.write(new byte[PART * 2 + 10]); // 3 parts

        Throwable thrown = catchThrowable(destination::commit);
        if (status == 412) {
            assertThat(thrown).isInstanceOf(FileDestinationCollisionException.class);
        } else {
            assertThat(thrown).isInstanceOf(FileDestinationException.class)
                .isNotInstanceOf(FileDestinationCollisionException.class)
                .hasMessageContaining("uploadId=up-1");
        }

        assertThat(stub.of(CreateMultipartUploadRequest.class)).singleElement()
            .satisfies(c -> assertThat(c.checksumAlgorithm()).isEqualTo(ChecksumAlgorithm.SHA256));
        List<UploadPartRequest> parts = stub.of(UploadPartRequest.class);
        assertThat(parts).extracting(UploadPartRequest::partNumber).containsExactly(1, 2, 3);
        assertThat(parts).allSatisfy(p -> assertThat(p.checksumSHA256()).isNotBlank());
        CompleteMultipartUploadRequest complete = stub.of(CompleteMultipartUploadRequest.class).get(0);
        assertThat(complete.ifNoneMatch()).isEqualTo("*");
        assertThat(complete.multipartUpload().parts())
            .extracting(p -> p.checksumSHA256())
            .containsExactlyElementsOf(parts.stream().map(UploadPartRequest::checksumSHA256).toList());
        assertThat(stub.of(AbortMultipartUploadRequest.class)).singleElement()
            .satisfies(a -> assertThat(a.uploadId()).isEqualTo("up-1"));
    }

    @Test
    void successful_commit_returns_the_receipt_verbatim() throws Exception {
        var stub = new StubS3();
        stub.answer = request -> PutObjectResponse.builder().eTag("\"abc\"").versionId("v1").build();
        var destination = new S3FileDestination(stub.client(), "b", "dir/k.csv", PART);
        destination.open().write(1);

        assertThat(destination.commit()).satisfies(r -> {
            assertThat(r.kind()).isEqualTo("s3");
            assertThat(r.location()).isEqualTo("s3://b/dir/k.csv");
            assertThat(r.etag()).isEqualTo("\"abc\"");
            assertThat(r.versionId()).isEqualTo("v1");
        });
    }

    @Test
    void a_part_size_below_the_s3_minimum_is_refused() {
        assertThatThrownBy(() -> new S3UploadStream(new StubS3().client(), "b", "k", PART - 1))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void a_blank_prefix_is_no_prefix() {
        assertThat(S3FileDestinationFactory.resolveKey("   ", "x.csv")).isEqualTo("x.csv");
    }

    @Test
    void prefix_is_joined_as_a_folder() {
        assertThat(S3FileDestinationFactory.resolveKey("", "x.csv")).isEqualTo("x.csv");
        assertThat(S3FileDestinationFactory.resolveKey("customers", "x.csv")).isEqualTo("customers/x.csv");
        assertThat(S3FileDestinationFactory.resolveKey("customers/", "x.csv")).isEqualTo("customers/x.csv");
        assertThatThrownBy(() -> S3FileDestinationFactory.resolveKey("/customers", "x.csv"))
            .isInstanceOf(FileDestinationException.class);
        assertThatThrownBy(() -> S3FileDestinationFactory.resolveKey("", "/x.csv"))
            .isInstanceOf(FileDestinationException.class);
        assertThatThrownBy(() -> S3FileDestinationFactory.resolveKey("customers", "/x.csv"))
            .isInstanceOf(FileDestinationException.class);
    }

    @Test
    void a_missing_bucket_or_filename_is_refused_before_any_client_is_built() {
        var factory = new S3FileDestinationFactory(null, TestOutbound.ADDRESSES);
        assertThatThrownBy(() -> factory.build(Map.of("filename", "x.csv")))
            .isInstanceOf(FileDestinationException.class).hasMessageContaining("'bucket' is required");
        assertThatThrownBy(() -> factory.build(Map.of("bucket", "b", "filename", " ")))
            .isInstanceOf(FileDestinationException.class).hasMessageContaining("'filename' is required");
    }

    // #2234: each failure says whose it is — a status the store answered about the request or the account is the
    // configuration's (the queue is suspended), a server or a network that failed is unreachable (it pauses)

    @ParameterizedTest(name = "HTTP {0} {1}: {2}")
    @CsvSource({"301, PermanentRedirect, REFUSED", "400, InvalidRequest, REFUSED", "403, AccessDenied, REFUSED",
        "404, NoSuchBucket, REFUSED", "408, RequestTimeout, UNREACHABLE", "409, ConditionalRequestConflict, UNREACHABLE",
        "429, SlowDown, UNREACHABLE", "500, InternalError, UNREACHABLE", "503, ServiceUnavailable, UNREACHABLE",
        "501, NotImplemented, UNREACHABLE", "507, InsufficientStorage, UNREACHABLE",
        "400, RequestTimeout, UNREACHABLE", "400, Throttling, UNREACHABLE"})
    void a_failure_status_maps_to_its_fault(int status, String code, Fault fault) throws Exception {
        var stub = new StubS3();
        stub.answer = commitFailsWith(status(status, code));
        var destination = new S3FileDestination(stub.client(), "b", "k", PART);
        destination.open().write(1);

        assertThat(catchThrowable(destination::commit)).isInstanceOf(FileDestinationException.class)
            .extracting(e -> ((FileDestinationException) e).fault()).isEqualTo(fault);
    }

    @Test
    void a_precheck_failure_takes_its_status_fault() {
        var stub = new StubS3();
        stub.answer = request -> { throw status(500, "InternalError"); };
        assertThat(faultOf(() -> S3FileDestinationFactory.precheck(stub.client(), "b", "k"))).isEqualTo(Fault.UNREACHABLE);

        stub.answer = request -> { throw status(400, "InvalidBucketName"); };
        assertThat(faultOf(() -> S3FileDestinationFactory.precheck(stub.client(), "b", "k"))).isEqualTo(Fault.REFUSED);
    }

    @Test
    void a_client_failure_is_unreachable() throws Exception {
        var stub = new StubS3();
        stub.answer = request -> { throw SdkClientException.create("connection refused"); };
        assertThat(faultOf(() -> S3FileDestinationFactory.precheck(stub.client(), "b", "k")))
            .isEqualTo(Fault.UNREACHABLE);

        stub.answer = commitFailsWith(SdkClientException.create("connection reset"));
        var destination = new S3FileDestination(stub.client(), "b", "k", PART);
        destination.open().write(1);
        assertThat(faultOf(destination::commit)).isEqualTo(Fault.UNREACHABLE);
    }

    /** The hub refuses the address S3's own host resolves to when it connects: the configuration's (final review). */
    @Test
    void an_address_refused_at_connect_is_refused() {
        var stub = new StubS3();
        stub.answer = request -> {
            throw SdkClientException.builder().message("connect")
                .cause(new OutboundRefusedException("the address is private")).build();
        };
        assertThat(faultOf(() -> S3FileDestinationFactory.precheck(stub.client(), "b", "k"))).isEqualTo(Fault.REFUSED);
    }

    /** A certificate the hub does not trust fails the same way on every attempt: the configuration's. */
    @Test
    void a_certificate_refusal_is_refused() throws Exception {
        var handshake = new SSLHandshakeException("PKIX path building failed");
        handshake.initCause(new CertificateException("unknown CA"));
        var stub = new StubS3();
        stub.answer = commitFailsWith(SdkClientException.builder().message("handshake").cause(handshake).build());
        var destination = new S3FileDestination(stub.client(), "b", "k", PART);
        destination.open().write(1);

        assertThat(faultOf(destination::commit)).isEqualTo(Fault.REFUSED);
    }

    @Test
    void a_credential_less_client_is_refused() {
        var factory = new S3FileDestinationFactory(SecretRefs.of(name -> null), TestOutbound.ADDRESSES);

        Throwable thrown = catchThrowable(() -> factory.build(Map.of("bucket", "b", "filename", "x.csv")));

        assertThat(thrown).isInstanceOf(FileDestinationException.class)
            .hasMessage("S3 destination: no secret named AWS_ACCESS_KEY_ID: lm secret set AWS_ACCESS_KEY_ID creates it");
        assertThat(((FileDestinationException) thrown).fault()).isEqualTo(Fault.REFUSED);
    }

    @Test
    void a_leading_slash_key_is_refused() {
        assertThat(faultOf(() -> S3FileDestinationFactory.resolveKey("", "/x.csv"))).isEqualTo(Fault.REFUSED);
    }

    static Fault faultOf(ThrowingCallable call) {
        Throwable thrown = catchThrowable(call);
        assertThat(thrown).isInstanceOf(FileDestinationException.class);
        return ((FileDestinationException) thrown).fault();
    }
}
