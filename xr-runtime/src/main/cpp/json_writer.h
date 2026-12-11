// Tiny streaming JSON writer for the native capability report (no dependencies). The caller is responsible for
// a well-formed sequence (Begin/End pairs, Key before each value inside objects); commas are inserted automatically.
#pragma once

#include <cinttypes>
#include <cmath>
#include <cstdio>
#include <string>
#include <vector>

namespace nuvioxr {

class JsonWriter {
public:
    JsonWriter& BeginObject() { Prefix(); out_ += '{'; first_.push_back(true); return *this; }
    JsonWriter& EndObject() { out_ += '}'; first_.pop_back(); return *this; }
    JsonWriter& BeginArray() { Prefix(); out_ += '['; first_.push_back(true); return *this; }
    JsonWriter& EndArray() { out_ += ']'; first_.pop_back(); return *this; }

    JsonWriter& Key(const char* key) {
        Prefix();
        AppendString(key);
        out_ += ':';
        afterKey_ = true;
        return *this;
    }

    JsonWriter& String(const char* value) { Prefix(); AppendString(value != nullptr ? value : ""); return *this; }
    JsonWriter& String(const std::string& value) { return String(value.c_str()); }
    JsonWriter& Bool(bool value) { Prefix(); out_ += value ? "true" : "false"; return *this; }
    JsonWriter& Int(int64_t value) {
        Prefix();
        char buf[32];
        snprintf(buf, sizeof(buf), "%" PRId64, value);
        out_ += buf;
        return *this;
    }
    JsonWriter& Double(double value) {
        Prefix();
        if (!std::isfinite(value)) {
            out_ += "null";
            return *this;
        }
        char buf[32];
        snprintf(buf, sizeof(buf), "%.4g", value);
        out_ += buf;
        return *this;
    }

    // Key + value shorthands.
    JsonWriter& Field(const char* key, const char* value) { return Key(key).String(value); }
    JsonWriter& Field(const char* key, const std::string& value) { return Key(key).String(value); }
    JsonWriter& FieldBool(const char* key, bool value) { return Key(key).Bool(value); }
    JsonWriter& FieldInt(const char* key, int64_t value) { return Key(key).Int(value); }
    JsonWriter& FieldDouble(const char* key, double value) { return Key(key).Double(value); }

    const std::string& str() const { return out_; }

private:
    void Prefix() {
        if (afterKey_) {
            afterKey_ = false;
            return;
        }
        if (!first_.empty()) {
            if (!first_.back()) out_ += ',';
            first_.back() = false;
        }
    }

    void AppendString(const char* s) {
        out_ += '"';
        for (const unsigned char* p = reinterpret_cast<const unsigned char*>(s); *p != 0; ++p) {
            switch (*p) {
                case '"': out_ += "\\\""; break;
                case '\\': out_ += "\\\\"; break;
                case '\n': out_ += "\\n"; break;
                case '\r': out_ += "\\r"; break;
                case '\t': out_ += "\\t"; break;
                default:
                    if (*p < 0x20) {
                        char buf[8];
                        snprintf(buf, sizeof(buf), "\\u%04x", *p);
                        out_ += buf;
                    } else {
                        out_ += static_cast<char>(*p);  // UTF-8 bytes pass through unchanged
                    }
            }
        }
        out_ += '"';
    }

    std::string out_;
    std::vector<bool> first_;
    bool afterKey_ = false;
};

}  // namespace nuvioxr
