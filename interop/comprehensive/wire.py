"""Small, read-only OPC UA client. Batch requests and exhaust continuations."""

import math
from collections import defaultdict
from datetime import datetime

from asyncua import ua

from expectations import INSTANCES


def render(value):
    """Stable JSON forms. Keep arrays ordered and preserve non-finite coordinates."""
    if isinstance(value, dict):
        return {k: render(v) for k, v in value.items()}
    if isinstance(value, (tuple, list)):
        return [render(x) for x in value]
    if isinstance(value, datetime):
        return value.isoformat()
    if isinstance(value, float) and not math.isfinite(value):
        return "NaN" if math.isnan(value) else str(value)
    if isinstance(value, ua.LocalizedText):
        return value.Text
    if isinstance(value, ua.NodeId):
        return value.to_string()
    if isinstance(value, ua.QualifiedName):
        return f"{value.NamespaceIndex}:{value.Name}"
    if isinstance(value, ua.Range):
        return [value.Low, value.High]
    if isinstance(value, ua.EUInformation):
        return {
            "namespaceUri": value.NamespaceUri,
            "unitId": value.UnitId,
            "displayName": value.DisplayName.Text,
            "description": value.Description.Text,
        }
    if isinstance(value, ua.EnumValueType):
        return [value.Value, value.DisplayName.Text]
    if isinstance(value, (int, float, str, type(None))):
        return value
    return repr(value)


def batches(items, size):
    values = list(dict.fromkeys(items))
    for offset in range(0, len(values), size):
        yield values[offset : offset + size]


class Wire:
    def __init__(
        self, client, namespaces, vocabulary, *, model_uri=None, instance_uri=INSTANCES
    ):
        self.client = client
        self.namespaces = namespaces
        self.vocabulary = vocabulary
        self.mi = namespaces.index(model_uri or vocabulary.uri)
        self.ii = namespaces.index(instance_uri)
        if self.mi == self.ii or not self.mi or not self.ii:
            raise ValueError("Expected distinct companion, instance and UA namespaces")
        self.data = defaultdict(dict)
        self.links = defaultdict(list)

    def instance(self, path):
        return ua.NodeId(path, self.ii)

    def root(self, text):
        """Resolve browse entry points separately from the NodeSet's local indexes."""
        if text is None:
            return self.instance("devices")
        if text.startswith("nsu="):
            uri, _, suffix = text[4:].partition(";")
            text = f"ns={self.namespaces.index(uri)};{suffix}"
        return ua.NodeId.from_string(text)

    def published(self, number):
        return ua.NodeId(number, self.mi)

    def resolve(self, text):
        if text.startswith("ns=1;i="):
            return self.published(int(text.split("i=")[1]))
        return ua.NodeId.from_string(text)

    def type_id(self, name):
        entry = self.vocabulary.types.get(name)
        if entry:
            return self.published(entry["id"])
        return ua.NodeId(getattr(ua.ObjectIds, name))

    async def read(self, requests):
        for batch in batches(requests, 128):
            params = ua.ReadParameters(
                TimestampsToReturn=ua.TimestampsToReturn.Both,
                NodesToRead=[
                    ua.ReadValueId(NodeId=node, AttributeId=ua.AttributeIds[attr])
                    for node, attr in batch
                ],
            )
            responses = await self.client.uaclient.read(params)
            for (node, attr), value in zip(batch, responses, strict=True):
                self.data[node][attr] = value

    def value(self, node, attribute="Value"):
        item = self.data[node].get(attribute)
        if item is None or item.Value is None:
            return None
        return item.Value.Value

    async def browse(self, nodes):
        for batch in batches(nodes, 48):
            params = ua.BrowseParameters(
                NodesToBrowse=[
                    ua.BrowseDescription(
                        NodeId=node,
                        BrowseDirection=ua.BrowseDirection.Both,
                        ResultMask=ua.BrowseResultMask.All,
                    )
                    for node in batch
                ]
            )
            responses = await self.client.uaclient.browse(params)
            for node, result in zip(batch, responses, strict=True):
                self.links[node] = list(result.References or [])
                while result.ContinuationPoint:
                    more = ua.BrowseNextParameters(
                        ContinuationPoints=[result.ContinuationPoint]
                    )
                    (result,) = await self.client.uaclient.browse_next(more)
                    result.StatusCode.check()
                    self.links[node].extend(result.References)

    def references(self, node, name, forward=True):
        kind = self.type_id(name)
        return [
            ref
            for ref in self.links[node]
            if ref.ReferenceTypeId == kind and ref.IsForward == forward
        ]

    def targets(self, node, name, forward=True):
        return [ref.NodeId for ref in self.references(node, name, forward)]
