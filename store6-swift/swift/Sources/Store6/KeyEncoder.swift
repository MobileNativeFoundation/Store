import Foundation

/// Writes a key as JSON that `JSONDecoder` can read.
///
/// The store finds a value by this text, so an update of the system must not change it.
/// `JSONEncoder` is unsuitable because its `sortedKeys` option has had two different orders.
struct KeyEncoder: Encoder {
    let codingPath: [any CodingKey]
    let userInfo: [CodingUserInfoKey: Any] = [:]
    private let node: JSONNode

    static func json(_ key: some Encodable) throws -> String {
        let node = JSONNode()
        try KeyEncoder(codingPath: [], node: node).encode(key)
        return node.json
    }

    func container<Key: CodingKey>(keyedBy type: Key.Type) -> KeyedEncodingContainer<Key> {
        node.becomeObject()
        return KeyedEncodingContainer(ObjectContainer<Key>(encoder: self))
    }

    func unkeyedContainer() -> any UnkeyedEncodingContainer {
        node.becomeArray()
        return ArrayContainer(encoder: self)
    }

    func singleValueContainer() -> any SingleValueEncodingContainer { self }

    fileprivate var elementCount: Int { node.elementCount }

    fileprivate func member(_ key: any CodingKey) -> KeyEncoder {
        KeyEncoder(codingPath: codingPath + [key], node: node.addMember(key.stringValue))
    }

    fileprivate func element() -> KeyEncoder {
        let index = PathComponent(intValue: node.elementCount)
        return KeyEncoder(codingPath: codingPath + [index], node: node.addElement())
    }
}

extension KeyEncoder: SingleValueEncodingContainer {
    func encodeNil() { node.set("null") }

    func encode<Value: Encodable>(_ value: Value) throws {
        switch value {
        case let value as Bool: node.set(value ? "true" : "false")
        case let value as String: node.set(quoted(value))
        case let value as any FixedWidthInteger: node.set("\(value)")
        case let value as Double: try encodeNumber(value, isFinite: value.isFinite)
        case let value as Float: try encodeNumber(value, isFinite: value.isFinite)
        // JSONDecoder expects these three types in JSON's own form and not in the form of their `encode`.
        case let value as Decimal: try encodeNumber(value, isFinite: value.isFinite)
        case let value as URL: node.set(quoted(value.absoluteString))
        case let value as Data: node.set(quoted(value.base64EncodedString()))
        default: try value.encode(to: self)
        }
    }

    private func encodeNumber(_ number: some CustomStringConvertible, isFinite: Bool) throws {
        guard isFinite else {
            let context = EncodingError.Context(
                codingPath: codingPath,
                debugDescription: "JSON has no form for \(number)."
            )
            throw EncodingError.invalidValue(number, context)
        }
        node.set(number.description)
    }
}

private struct ObjectContainer<Key: CodingKey>: KeyedEncodingContainerProtocol {
    let encoder: KeyEncoder
    var codingPath: [any CodingKey] { encoder.codingPath }

    func encodeNil(forKey key: Key) { encoder.member(key).encodeNil() }

    func encode(_ value: some Encodable, forKey key: Key) throws {
        try encoder.member(key).encode(value)
    }

    func nestedContainer<NestedKey: CodingKey>(
        keyedBy type: NestedKey.Type,
        forKey key: Key
    ) -> KeyedEncodingContainer<NestedKey> {
        encoder.member(key).container(keyedBy: type)
    }

    func nestedUnkeyedContainer(forKey key: Key) -> any UnkeyedEncodingContainer {
        encoder.member(key).unkeyedContainer()
    }

    func superEncoder() -> any Encoder { encoder.member(PathComponent(stringValue: "super")) }

    func superEncoder(forKey key: Key) -> any Encoder { encoder.member(key) }
}

private struct ArrayContainer: UnkeyedEncodingContainer {
    let encoder: KeyEncoder
    var codingPath: [any CodingKey] { encoder.codingPath }
    var count: Int { encoder.elementCount }

    func encodeNil() { encoder.element().encodeNil() }

    func encode(_ value: some Encodable) throws { try encoder.element().encode(value) }

    func nestedContainer<NestedKey: CodingKey>(
        keyedBy type: NestedKey.Type
    ) -> KeyedEncodingContainer<NestedKey> {
        encoder.element().container(keyedBy: type)
    }

    func nestedUnkeyedContainer() -> any UnkeyedEncodingContainer {
        encoder.element().unkeyedContainer()
    }

    func superEncoder() -> any Encoder { encoder.element() }
}

private struct PathComponent: CodingKey {
    let stringValue: String
    let intValue: Int?

    init(stringValue: String) {
        self.stringValue = stringValue
        intValue = nil
    }

    init(intValue: Int) {
        stringValue = "\(intValue)"
        self.intValue = intValue
    }
}

/// A part of the JSON text. It is a class because containers fill it after it has its place.
private final class JSONNode {
    private enum Content {
        case scalar(String)
        case array([JSONNode])
        case object([String: JSONNode])
    }

    /// A type that encodes nothing becomes an empty object.
    private var content = Content.object([:])

    var json: String {
        switch content {
        case .scalar(let text):
            return text
        case .array(let elements):
            return "[" + elements.map(\.json).joined(separator: ",") + "]"
        case .object(let members):
            let sorted = members.sorted { $0.key.utf8.lexicographicallyPrecedes($1.key.utf8) }
            return "{" + sorted.map { quoted($0.key) + ":" + $0.value.json }.joined(separator: ",") + "}"
        }
    }

    var elementCount: Int {
        if case .array(let elements) = content { elements.count } else { 0 }
    }

    func set(_ text: String) { content = .scalar(text) }

    func becomeArray() {
        if case .array = content { return }
        content = .array([])
    }

    func becomeObject() {
        if case .object = content { return }
        content = .object([:])
    }

    func addElement() -> JSONNode {
        let node = JSONNode()
        if case .array(let elements) = content { content = .array(elements + [node]) }
        return node
    }

    func addMember(_ name: String) -> JSONNode {
        let node = JSONNode()
        if case .object(var members) = content {
            members[name] = node
            content = .object(members)
        }
        return node
    }
}

private func quoted(_ text: String) -> String {
    var result = "\""
    for scalar in text.unicodeScalars {
        switch scalar {
        case "\"": result += "\\\""
        case "\\": result += "\\\\"
        case "\u{0}"..."\u{1F}": result += String(format: "\\u%04x", scalar.value)
        default: result.unicodeScalars.append(scalar)
        }
    }
    return result + "\""
}
