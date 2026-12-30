#include <jni.h>
#include <stdint.h>
#include <stddef.h>

#define JNI_NAME(name) Java_com_lunaexplorer_app_storage_lunacrypt_NativeLunaCrypt_##name
#define CLASS(name) "com/lunaexplorer/app/storage/lunacrypt/" name

enum { INVALID = 1, NOT_FOUND = 2, INTERNAL = 11, PASSWORD_DIGEST_BYTES = 32, TRANSFER_BYTES = 128 * 1024 };

typedef int32_t (*EmitEntry)(void *, const uint16_t *, size_t, int64_t, int32_t, int64_t);
typedef int32_t (*StartList)(void *, int32_t);
typedef int32_t (*ReadStream)(void *, uint8_t *, size_t);
typedef int32_t (*CopyRead)(void *, const uint8_t *, size_t);

extern int64_t lcrypt_create(const uint16_t *, size_t, const uint8_t *, size_t, int64_t, int32_t, int32_t, int64_t,
    int32_t, int32_t, int32_t, int32_t);
extern int64_t lcrypt_open(const uint16_t *, size_t, const uint8_t *, size_t, int32_t, const uint8_t *, size_t);
extern int32_t lcrypt_close(int64_t);
extern int32_t lcrypt_password_config(int64_t, void *, CopyRead);
extern int64_t lcrypt_names_equal(const uint16_t *, size_t, const uint16_t *, size_t);
extern int32_t lcrypt_stat(int64_t, const uint16_t *, size_t, void *, EmitEntry);
extern int32_t lcrypt_list(int64_t, const uint16_t *, size_t, void *, StartList, EmitEntry);
extern int32_t lcrypt_mkdir(int64_t, const uint16_t *, size_t);
extern int32_t lcrypt_add(int64_t, const uint16_t *, size_t, int64_t, void *, ReadStream);
extern int32_t lcrypt_move(int64_t, const uint16_t *, size_t, const uint16_t *, size_t);
extern int32_t lcrypt_remove(int64_t, const uint16_t *, size_t);
extern int32_t lcrypt_remove_many(int64_t, const uint16_t *, size_t, int32_t, int64_t);
extern int64_t lcrypt_available(int64_t);
extern int32_t lcrypt_details(int64_t, jlong *, size_t);
extern int64_t lcrypt_open_reader(int64_t, const uint16_t *, size_t);
extern int64_t lcrypt_reader_read(int64_t, int64_t, int32_t, void *, CopyRead);
extern int32_t lcrypt_close_reader(int64_t);
extern int32_t lcrypt_publish(int64_t, const uint16_t *, size_t, int64_t, const uint16_t *, size_t, int64_t);

static void failure(JNIEnv *env, jint code) {
    if (code <= 0 || (*env)->ExceptionCheck(env)) return;
    jclass type = (*env)->FindClass(env, CLASS("LunaCryptNativeException"));
    if (!type) return;
    jmethodID constructor = (*env)->GetMethodID(env, type, "<init>", "(I)V");
    if (!constructor) return;
    jthrowable error = (*env)->NewObject(env, type, constructor, code);
    if (error) (*env)->Throw(env, error);
}

static jlong value(JNIEnv *env, int64_t result) {
    if (result >= 0) return result;
    failure(env, (jint)-result);
    return 0;
}

typedef struct {
    const jchar *chars;
    size_t len;
} Text;

static Text text(JNIEnv *env, jstring string) {
    Text result = { (*env)->GetStringChars(env, string, NULL), 0 };
    if (result.chars) result.len = (size_t)(*env)->GetStringLength(env, string);
    return result;
}

static void release(JNIEnv *env, jstring string, Text value) {
    if (value.chars) (*env)->ReleaseStringChars(env, string, value.chars);
}

static void wipe(uint8_t *buffer, size_t length) {
    volatile uint8_t *bytes = buffer;
    while (length-- > 0) *bytes++ = 0;
}

typedef struct {
    jlong size;
    jint chunk;
    jint cipher;
    jlong metadata;
    jboolean fill;
    jint memory_kib;
    jint passes;
    jint lanes;
} CreateRequest;

static jlong mount(JNIEnv *env, jstring path, jbyteArray password, jboolean read_only,
    const CreateRequest *create, jbyteArray expected_digest) {
    jsize count = (*env)->GetArrayLength(env, password);
    if (count < 1 || count > 4096) return value(env, -INVALID);
    uint8_t digest[PASSWORD_DIGEST_BYTES];
    if (expected_digest) {
        if ((*env)->GetArrayLength(env, expected_digest) != sizeof(digest)) return value(env, -INVALID);
        (*env)->GetByteArrayRegion(env, expected_digest, 0, sizeof(digest), (jbyte *)digest);
        if ((*env)->ExceptionCheck(env)) return 0;
    }
    Text name = text(env, path);
    if (!name.chars) return 0;
    uint8_t secret[4096];
    (*env)->GetByteArrayRegion(env, password, 0, count, (jbyte *)secret);
    int64_t result = -INTERNAL;
    if (!(*env)->ExceptionCheck(env)) {
        result = create ? lcrypt_create(name.chars, name.len, secret, (size_t)count, create->size, create->chunk,
            create->cipher, create->metadata, create->fill, create->memory_kib, create->passes, create->lanes)
            : lcrypt_open(name.chars, name.len, secret, (size_t)count, read_only,
                expected_digest ? digest : NULL, expected_digest ? sizeof(digest) : 0);
    }
    wipe(secret, (size_t)count);
    release(env, path, name);
    return value(env, result);
}

JNIEXPORT jlong JNICALL JNI_NAME(create)(JNIEnv *env, jobject self, jstring path, jbyteArray password,
    jlong size, jint chunk, jint cipher, jlong metadata, jboolean fill, jint memory_kib, jint passes, jint lanes) {
    const CreateRequest create = { .size = size, .chunk = chunk, .cipher = cipher, .metadata = metadata,
        .fill = fill, .memory_kib = memory_kib, .passes = passes, .lanes = lanes };
    return mount(env, path, password, JNI_FALSE, &create, NULL);
}

JNIEXPORT jlong JNICALL JNI_NAME(open)(JNIEnv *env, jobject self, jstring path, jbyteArray password,
    jboolean read_only, jbyteArray expected_digest) {
    return mount(env, path, password, read_only, NULL, expected_digest);
}

JNIEXPORT void JNICALL JNI_NAME(close)(JNIEnv *env, jobject self, jlong handle) {
    failure(env, lcrypt_close(handle));
}

typedef struct {
    JNIEnv *env;
    jbyteArray bytes;
} ConfigSink;

static int32_t copy_config(void *context, const uint8_t *bytes, size_t count) {
    ConfigSink *sink = context;
    JNIEnv *env = sink->env;
    sink->bytes = (*env)->NewByteArray(env, (jsize)count);
    if (!sink->bytes) return 0;
    (*env)->SetByteArrayRegion(env, sink->bytes, 0, (jsize)count, (const jbyte *)bytes);
    return !(*env)->ExceptionCheck(env);
}

JNIEXPORT jbyteArray JNICALL JNI_NAME(passwordConfig)(JNIEnv *env, jobject self, jlong handle) {
    ConfigSink sink = { .env = env };
    failure(env, lcrypt_password_config(handle, &sink, copy_config));
    return sink.bytes;
}

JNIEXPORT jlongArray JNICALL JNI_NAME(details)(JNIEnv *env, jobject self, jlong handle) {
    jlong values[13];
    int32_t status = lcrypt_details(handle, values, sizeof(values) / sizeof(values[0]));
    if (status != 0) {
        failure(env, status);
        return NULL;
    }
    jlongArray result = (*env)->NewLongArray(env, sizeof(values) / sizeof(values[0]));
    if (result) (*env)->SetLongArrayRegion(env, result, 0, sizeof(values) / sizeof(values[0]), values);
    return result;
}

JNIEXPORT jboolean JNICALL JNI_NAME(namesEqual)(JNIEnv *env, jobject self, jstring left, jstring right) {
    Text first = text(env, left);
    if (!first.chars) return JNI_FALSE;
    Text second = text(env, right);
    int64_t result = second.chars ? lcrypt_names_equal(first.chars, first.len, second.chars, second.len) : -INTERNAL;
    release(env, right, second);
    release(env, left, first);
    return value(env, result) != 0;
}

typedef struct {
    JNIEnv *env;
    jclass type;
    jmethodID constructor;
    jobject item;
    jobjectArray array;
    jsize next;
} EntrySink;

static int32_t start_list(void *context, int32_t count) {
    EntrySink *sink = context;
    sink->array = (*sink->env)->NewObjectArray(sink->env, count, sink->type, NULL);
    return sink->array != NULL;
}

static int32_t emit_entry(void *context, const uint16_t *path, size_t length, int64_t size, int32_t directory, int64_t revision) {
    EntrySink *sink = context;
    JNIEnv *env = sink->env;
    jstring name = (*env)->NewString(env, path, (jsize)length);
    if (!name) return 0;
    jobject item = (*env)->NewObject(env, sink->type, sink->constructor, name, (jlong)size, (jboolean)directory, (jlong)revision);
    (*env)->DeleteLocalRef(env, name);
    if (!item) return 0;
    if (sink->array) {
        (*env)->SetObjectArrayElement(env, sink->array, sink->next++, item);
        (*env)->DeleteLocalRef(env, item);
    } else {
        sink->item = item;
    }
    return !(*env)->ExceptionCheck(env);
}

static EntrySink entry_sink(JNIEnv *env) {
    EntrySink sink = { .env = env, .type = (*env)->FindClass(env, CLASS("LunaCryptNativeEntry")) };
    if (sink.type) sink.constructor = (*env)->GetMethodID(env, sink.type, "<init>", "(Ljava/lang/String;JZJ)V");
    return sink;
}

JNIEXPORT jobject JNICALL JNI_NAME(stat)(JNIEnv *env, jobject self, jlong handle, jstring path) {
    EntrySink sink = entry_sink(env);
    if (!sink.constructor) return NULL;
    Text name = text(env, path);
    if (!name.chars) return NULL;
    int32_t status = lcrypt_stat(handle, name.chars, name.len, &sink, emit_entry);
    release(env, path, name);
    if (status != NOT_FOUND) failure(env, status);
    return sink.item;
}

JNIEXPORT jobjectArray JNICALL JNI_NAME(list)(JNIEnv *env, jobject self, jlong handle, jstring path) {
    EntrySink sink = entry_sink(env);
    if (!sink.constructor) return NULL;
    Text name = text(env, path);
    if (!name.chars) return NULL;
    int32_t status = lcrypt_list(handle, name.chars, name.len, &sink, start_list, emit_entry);
    release(env, path, name);
    failure(env, status);
    return sink.array;
}

typedef int32_t (*PathOperation)(int64_t, const uint16_t *, size_t);

static void path_operation(JNIEnv *env, jlong handle, jstring path, PathOperation operation) {
    Text name = text(env, path);
    if (!name.chars) return;
    int32_t status = operation(handle, name.chars, name.len);
    release(env, path, name);
    failure(env, status);
}

JNIEXPORT void JNICALL JNI_NAME(mkdir)(JNIEnv *env, jobject self, jlong handle, jstring path) {
    path_operation(env, handle, path, lcrypt_mkdir);
}

JNIEXPORT void JNICALL JNI_NAME(remove)(JNIEnv *env, jobject self, jlong handle, jstring path) {
    path_operation(env, handle, path, lcrypt_remove);
}

JNIEXPORT void JNICALL JNI_NAME(removeMany)(JNIEnv *env, jobject self, jlong handle, jcharArray paths,
                                           jint count, jlong generation) {
    jsize length = (*env)->GetArrayLength(env, paths);
    jchar *buffer = (*env)->GetCharArrayElements(env, paths, NULL);
    if (!buffer) return;
    int32_t status = lcrypt_remove_many(handle, buffer, (size_t)length, count, generation);
    wipe((uint8_t *)buffer, (size_t)length * sizeof(jchar));
    (*env)->ReleaseCharArrayElements(env, paths, buffer, JNI_ABORT);
    failure(env, status);
}

typedef struct {
    JNIEnv *env;
    jobject input;
    jmethodID read;
    jbyteArray buffer;
} Stream;

static int32_t stream_read(void *context, uint8_t *output, size_t length) {
    Stream *stream = context;
    JNIEnv *env = stream->env;
    jsize limit = length < TRANSFER_BYTES ? (jsize)length : TRANSFER_BYTES;
    jint count = (*env)->CallIntMethod(env, stream->input, stream->read, stream->buffer, 0, limit);
    if ((*env)->ExceptionCheck(env) || count < -1 || count > limit) return -2;
    if (count > 0) {
        (*env)->GetByteArrayRegion(env, stream->buffer, 0, count, (jbyte *)output);
        if ((*env)->ExceptionCheck(env)) return -2;
    }
    return count;
}

static void wipe_stream_buffer(JNIEnv *env, jbyteArray buffer) {
    jthrowable pending = (*env)->ExceptionOccurred(env);
    if (pending) (*env)->ExceptionClear(env);
    static const jbyte zeros[4096] = { 0 };
    for (jsize offset = 0; offset < TRANSFER_BYTES; offset += (jsize)sizeof(zeros)) {
        (*env)->SetByteArrayRegion(env, buffer, offset, (jsize)sizeof(zeros), zeros);
        if ((*env)->ExceptionCheck(env)) break;
    }
    if (pending) {
        (*env)->ExceptionClear(env);
        (*env)->Throw(env, pending);
    }
}

JNIEXPORT void JNICALL JNI_NAME(addFile)(JNIEnv *env, jobject self, jlong handle, jstring path, jlong size, jobject input) {
    jclass type = (*env)->FindClass(env, "java/io/InputStream");
    if (!type) return;
    jmethodID read = (*env)->GetMethodID(env, type, "read", "([BII)I");
    if (!read) return;
    jbyteArray buffer = (*env)->NewByteArray(env, TRANSFER_BYTES);
    if (!buffer) return;
    Text name = text(env, path);
    if (!name.chars) return;
    Stream stream = { env, input, read, buffer };
    int32_t status = lcrypt_add(handle, name.chars, name.len, size, &stream, stream_read);
    release(env, path, name);
    wipe_stream_buffer(env, buffer);
    failure(env, status);
}

static void move(JNIEnv *env, jlong handle, jstring source, jstring destination, int publish, jlong from_revision, jlong to_revision) {
    Text from = text(env, source);
    if (!from.chars) return;
    Text to = text(env, destination);
    if (to.chars) {
        int32_t status = publish
            ? lcrypt_publish(handle, from.chars, from.len, from_revision, to.chars, to.len, to_revision)
            : lcrypt_move(handle, from.chars, from.len, to.chars, to.len);
        release(env, destination, to);
        release(env, source, from);
        failure(env, status);
    } else {
        release(env, source, from);
    }
}

JNIEXPORT void JNICALL JNI_NAME(move)(JNIEnv *env, jobject self, jlong handle, jstring source, jstring destination) {
    move(env, handle, source, destination, 0, 0, 0);
}

JNIEXPORT void JNICALL JNI_NAME(publish)(JNIEnv *env, jobject self, jlong handle, jstring source, jlong source_revision,
    jstring destination, jlong destination_revision) {
    move(env, handle, source, destination, 1, source_revision, destination_revision);
}

JNIEXPORT jlong JNICALL JNI_NAME(availableBytes)(JNIEnv *env, jobject self, jlong handle) {
    return value(env, lcrypt_available(handle));
}

JNIEXPORT jlong JNICALL JNI_NAME(openReader)(JNIEnv *env, jobject self, jlong handle, jstring path) {
    Text name = text(env, path);
    if (!name.chars) return 0;
    int64_t result = lcrypt_open_reader(handle, name.chars, name.len);
    release(env, path, name);
    return value(env, result);
}

typedef struct {
    JNIEnv *env;
    jbyteArray buffer;
    jsize offset;
} ReadDestination;

static int32_t copy_read(void *context, const uint8_t *bytes, size_t length) {
    ReadDestination *destination = context;
    JNIEnv *env = destination->env;
    (*env)->SetByteArrayRegion(env, destination->buffer, destination->offset, (jsize)length, (const jbyte *)bytes);
    return !(*env)->ExceptionCheck(env);
}

JNIEXPORT jint JNICALL JNI_NAME(readerRead)(JNIEnv *env, jobject self, jlong reader, jlong position,
    jbyteArray buffer, jint offset, jint length) {
    jsize capacity = (*env)->GetArrayLength(env, buffer);
    if (offset < 0 || length < 0 || offset > capacity || length > capacity - offset) return (jint)value(env, -INVALID);
    ReadDestination destination = { env, buffer, offset };
    int64_t count = lcrypt_reader_read(reader, position, length, &destination, copy_read);
    if (count == 0 && length != 0) return -1;
    return (jint)value(env, count);
}

JNIEXPORT void JNICALL JNI_NAME(closeReader)(JNIEnv *env, jobject self, jlong reader) {
    failure(env, lcrypt_close_reader(reader));
}

typedef struct {
    JNIEnv *env;
    jobject vault;
    jmethodID exchange, emit;
} Lockbox;

typedef int32_t (*Exchange)(void *, int32_t, const uint8_t *, size_t, const uint8_t *, size_t,
    const uint8_t *, size_t, int32_t, void *, CopyRead);
typedef int32_t (*EmitRow)(void *, const uint16_t *, size_t, int64_t);

extern int64_t lockbox_call(int64_t, int32_t, const uint16_t *, size_t, int64_t, const uint8_t *, size_t,
    void *, Exchange, EmitRow, void *, ReadStream, void *, CopyRead, int32_t);

static int32_t lockbox_emit(void *context, const uint16_t *name, size_t length, int64_t size) {
    Lockbox *box = context;
    JNIEnv *env = box->env;
    if (length > INT32_MAX) return 0;
    jstring string = (*env)->NewString(env, name, (jsize)length);
    if (!string) return 0;
    (*env)->CallVoidMethod(env, box->vault, box->emit, string, (jlong)size);
    (*env)->DeleteLocalRef(env, string);
    return !(*env)->ExceptionCheck(env);
}

static jbyteArray ciphertext(JNIEnv *env, const uint8_t *bytes, size_t size) {
    jbyteArray array = (*env)->NewByteArray(env, (jsize)size);
    if (array && size) (*env)->SetByteArrayRegion(env, array, 0, (jsize)size, (const jbyte *)bytes);
    return (*env)->ExceptionCheck(env) ? NULL : array;
}

extern int64_t lockbox_local(int64_t, int32_t, const uint16_t *, size_t, int32_t,
    const uint8_t *, size_t, const uint8_t *, size_t, void *, CopyRead);

typedef struct {
    JNIEnv *env;
    jobjectArray output;
    jsize count;
} LocalReply;

static int32_t local_reply(void *context, const uint8_t *bytes, size_t size) {
    LocalReply *reply = context;
    JNIEnv *env = reply->env;
    if (size > INT32_MAX || !reply->output || reply->count >= 2) return 0;
    jbyteArray array = ciphertext(env, bytes, size);
    if (!array) return 0;
    (*env)->SetObjectArrayElement(env, reply->output, reply->count++, array);
    (*env)->DeleteLocalRef(env, array);
    return !(*env)->ExceptionCheck(env);
}

JNIEXPORT jlong JNICALL Java_com_lunaexplorer_app_storage_lockbox_LocalLockboxBridge_invoke(
    JNIEnv *env, jobject bridge, jlong id, jint action, jstring name, jint limit, jbyteArray expected,
    jbyteArray bytes, jobjectArray output) {
    (void)bridge;
    if (!name || (output && (*env)->GetArrayLength(env, output) != 2)) return -INVALID;
    jsize expected_length = expected ? (*env)->GetArrayLength(env, expected) : 0;
    jsize length = bytes ? (*env)->GetArrayLength(env, bytes) : 0;
    if (expected && expected_length != 32) return -INVALID;
    Text key = text(env, name);
    if (!key.chars) return -INTERNAL;
    LocalReply reply = { env, output, 0 };
    jlong result = -INTERNAL;
    jbyte *revision = expected ? (*env)->GetByteArrayElements(env, expected, NULL) : NULL;
    if (expected && !revision) goto done;
    jbyte *data = bytes ? (*env)->GetByteArrayElements(env, bytes, NULL) : NULL;
    if (bytes && !data) goto done;
    result = lockbox_local(id, action, key.chars, key.len, limit, (const uint8_t *)revision, expected_length,
        (const uint8_t *)data, length, &reply, local_reply);
    if (data) (*env)->ReleaseByteArrayElements(env, bytes, data, JNI_ABORT);
done:
    if (revision) (*env)->ReleaseByteArrayElements(env, expected, revision, JNI_ABORT);
    release(env, name, key);
    return result;
}

static int32_t lockbox_exchange(void *context, int32_t action, const uint8_t *name, size_t length,
    const uint8_t *expected, size_t expected_length, const uint8_t *body, size_t body_length, int32_t limit,
    void *reply, CopyRead receive) {
    Lockbox *box = context;
    JNIEnv *env = box->env;
    if (length > 64 || expected_length > INT32_MAX || body_length > INT32_MAX ||
        (*env)->PushLocalFrame(env, 8) < 0) return 0;
    int result = 0;
    // Only ASCII object identifiers are passed to the storage adapter.
    char key[65] = {0};
    for (size_t i = 0; i < length; ++i) key[i] = (char)name[i];
    jstring object = (*env)->NewStringUTF(env, key);
    if (!object) goto done;
    jbyteArray revision = expected_length ? ciphertext(env, expected, expected_length) : NULL;
    if (expected_length && !revision) goto done;
    jbyteArray data = body_length ? ciphertext(env, body, body_length) : NULL;
    if (body_length && !data) goto done;
    jobjectArray response = (*env)->CallObjectMethod(env, box->vault, box->exchange, (jint)action,
        object, revision, data, (jint)limit);
    if ((*env)->ExceptionCheck(env) || !response) goto done;
    jsize count = (*env)->GetArrayLength(env, response);
    if (count > 2) goto done;
    for (jsize i = 0; i < count; ++i) {
        jbyteArray item = (*env)->GetObjectArrayElement(env, response, i);
        if (!item) goto done;
        jsize size = (*env)->GetArrayLength(env, item);
        jbyte *ptr = (*env)->GetByteArrayElements(env, item, NULL);
        if (!ptr) goto done;
        int accepted = receive(reply, (const uint8_t *)ptr, (size_t)size);
        (*env)->ReleaseByteArrayElements(env, item, ptr, JNI_ABORT);
        if (!accepted) goto done;
    }
    result = 1;
done:
    (*env)->PopLocalFrame(env, NULL);
    return result;
}

JNIEXPORT jlong JNICALL Java_com_lunaexplorer_app_storage_lockbox_LockboxBridge_invoke(
    JNIEnv *env, jobject bridge, jobject self, jlong id, jint command, jcharArray arguments, jlong number,
    jbyteArray password, jobject input, jbyteArray output, jint offset, jint length) {
    (void)bridge;
    if (!self || !arguments) return -INVALID;
    jclass type = (*env)->GetObjectClass(env, self);
    if (!type) return -INTERNAL;
    Lockbox box = { env, self, NULL, NULL };
    box.exchange = (*env)->GetMethodID(env, type, "exchange", "(ILjava/lang/String;[B[BI)[[B");
    if (!box.exchange) return -INTERNAL;
    box.emit = (*env)->GetMethodID(env, type, "emit", "(Ljava/lang/String;J)V");
    if (!box.emit) return -INTERNAL;
    Stream source = { env, input, NULL, NULL };
    if (input) {
        jclass stream = (*env)->FindClass(env, "java/io/InputStream");
        if (!stream) return -INTERNAL;
        source.read = (*env)->GetMethodID(env, stream, "read", "([BII)I");
        if (!source.read) return -INTERNAL;
        source.buffer = (*env)->NewByteArray(env, TRANSFER_BYTES);
        if (!source.buffer) return -INTERNAL;
    }
    jsize capacity = output ? (*env)->GetArrayLength(env, output) : 0;
    if (offset < 0 || length < 0 || offset > capacity || length > capacity - offset) return -INVALID;
    ReadDestination destination = { env, output, offset };
    uint8_t secret[8192];
    jsize count = password ? (*env)->GetArrayLength(env, password) : 0;
    if (count > (jsize)sizeof(secret)) return -INVALID;
    jsize n = (*env)->GetArrayLength(env, arguments);
    jchar *args = n ? (*env)->GetCharArrayElements(env, arguments, NULL) : NULL;
    if (n && !args) return -INTERNAL;
    if (count) (*env)->GetByteArrayRegion(env, password, 0, count, (jbyte *)secret);
    int64_t result = -INTERNAL;
    if (!(*env)->ExceptionCheck(env)) {
        result = lockbox_call(id, command, args, (size_t)n, number, secret, (size_t)count,
            &box, lockbox_exchange, lockbox_emit, input ? &source : NULL, stream_read, &destination, copy_read, length);
    }
    wipe(secret, (size_t)count);
    if (args) {
        wipe((uint8_t *)args, (size_t)n * sizeof(jchar));
        (*env)->ReleaseCharArrayElements(env, arguments, args, JNI_ABORT);
    }
    if (source.buffer) wipe_stream_buffer(env, source.buffer);
    return result;
}
