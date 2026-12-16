#include "../../main/cpp/neutron_lyric_hook.cpp"

#include <array>
#include <cassert>
#include <chrono>
#include <cstdio>
#include <numeric>

namespace {

struct TestTrack {
    std::array<uint8_t, 16> padding{};
    int64_t guid = 0;
};

struct TestSubgroup {
    std::array<uint8_t, 32> padding{};
    ListNode sentinel{};
};

class TestQueue {
public:
    TestQueue(size_t count, size_t groupSize)
        : tracks_(count), nodes_(count), groups_((count + groupSize - 1) / groupSize),
          groupNodes_(groups_.size()), entries_(count), buckets_(count + 1) {
        auto* sentinel = reinterpret_cast<ListNode*>(playlist() + 0x70);
        sentinel->next = sentinel->prev = sentinel;
        for (size_t group = 0; group < groups_.size(); ++group) {
            auto* trackSentinel = &groups_[group].sentinel;
            trackSentinel->next = trackSentinel->prev = trackSentinel;
            groupNodes_[group].value = &groups_[group];
            insertBefore(sentinel, &groupNodes_[group]);
        }
        for (size_t i = 0; i < count; ++i) {
            const auto group = i / groupSize;
            tracks_[i].guid = static_cast<int64_t>(i + 1);
            nodes_[i].value = &tracks_[i];
            insertBefore(&groups_[group].sentinel, &nodes_[i]);
            entries_[i] = {tracks_[i].guid, &groupNodes_[group], &nodes_[i], nullptr};
            buckets_[i + 1] = &entries_[i];
        }
        *reinterpret_cast<SubgroupHashEntry***>(playlist() + 0xf0) = buckets_.data();
        *reinterpret_cast<size_t*>(playlist() + 0xf8) = buckets_.size();
        *reinterpret_cast<ListNode**>(playlist() + 0x88) = &nodes_[count / 2];
        *reinterpret_cast<ListNode**>(playlist() + 0x80) = &groupNodes_[(count / 2) / groupSize];
    }

    uintptr_t playlist() { return reinterpret_cast<uintptr_t>(playlist_.data()); }

    std::vector<jlong> order() {
        std::vector<jlong> result;
        walkLinearTracks(playlist(), [&](int64_t guid, LinearTrackNodes node) {
            assert(entries_.at(guid - 1).subgroup_node == node.subgroup);
            assert(entries_.at(guid - 1).track_node == node.track);
            if (*reinterpret_cast<ListNode* const*>(playlist() + 0x88) == node.track) {
                assert(*reinterpret_cast<ListNode* const*>(playlist() + 0x80) == node.subgroup);
            }
            result.push_back(guid);
        });
        return result;
    }

private:
    alignas(8) std::array<uint8_t, 0x160> playlist_{};
    std::vector<TestTrack> tracks_;
    std::vector<ListNode> nodes_;
    std::vector<TestSubgroup> groups_;
    std::vector<ListNode> groupNodes_;
    std::vector<SubgroupHashEntry> entries_;
    std::vector<SubgroupHashEntry*> buckets_;
};

std::vector<jlong> movesFor(const std::vector<jlong>& target) {
    std::vector<jlong> moves;
    for (size_t i = 1; i < target.size(); ++i) {
        moves.push_back(target[i]);
        moves.push_back(target[i - 1]);
        moves.push_back(1);
    }
    return moves;
}

void testQueueInsertion() {
    TestQueue queue(6, 3);
    const auto plist = queue.playlist();
    auto* groups = reinterpret_cast<ListNode*>(plist + 0x70);
    auto* first = subgroupTracks(groups->next);
    auto* second = subgroupTracks(groups->prev);
    auto* oldTail = first->prev;
    auto* staleCursor = *reinterpret_cast<ListNode* const*>(plist + 0x88);

    TestTrack duplicate{{}, 4}, laterTrack{{}, 8};
    ListNode duplicateNode{}, laterNode{}, emptyPool{};
    duplicateNode.value = &duplicate;
    laterNode.value = &laterTrack;
    emptyPool.next = emptyPool.prev = &emptyPool;
    assert(!appendedQueueTail(&emptyPool, &emptyPool, 4));
    assert(!appendedQueueTail(first, oldTail, trackGuid(oldTail->value)));
    insertBefore(first, &duplicateNode);
    assert(!appendedQueueTail(first, oldTail, 8));
    assert(appendedQueueTail(first, oldTail, 4) == &duplicateNode);
    assert(resolveLinearCursor(plist, &duplicate).node == &duplicateNode);
    assert(resolveLinearCursor(plist, staleCursor->value).node == staleCursor);

    auto* anchor = placeQueueEntryAfter(staleCursor, &duplicateNode);
    placeQueueEntryAfter(anchor, &laterNode);
    laterPlaylist = plist;
    laterPlaylistGuid = 0;
    laterPlaylistType = 0;
    laterTracks = {{&duplicate, 4}, {&laterTrack, 8}};
    QueueTrackIdentities pending;
    assert(playLaterAnchor(staleCursor, second, laterTracks, &pending) == &laterNode);
    assert(pending.size() == 2);
    assert(first->prev == oldTail && duplicateNode.next == &laterNode);

    ListNode shuffled{}, playing{}, shuffledDuplicate{}, shuffledLater{}, unrelated{};
    shuffled.next = shuffled.prev = &shuffled;
    playing.value = staleCursor->value;
    unrelated.value = oldTail->value;
    shuffledDuplicate.value = &duplicate;
    shuffledLater.value = &laterTrack;
    for (auto* node : {&shuffledLater, &playing, &unrelated, &shuffledDuplicate}) {
        insertBefore(&shuffled, node);
    }
    pinPendingShuffleTracks(plist, &shuffled, &playing);
    assert(shuffled.next == &playing && playing.next == &shuffledDuplicate);
    assert(shuffledDuplicate.next == &shuffledLater && shuffledLater.next == &unrelated);
    laterTracks.clear();
    laterPlaylist = 0;
}

void testQueueSourceRestoration() {
    TestQueue queue(6, 3);
    auto* groups = reinterpret_cast<ListNode*>(queue.playlist() + 0x70);
    auto* first = subgroupTracks(groups->next);
    auto* second = subgroupTracks(groups->prev);
    TestTrack later{{}, 4};
    TestTrack albumTrack{{}, 8};
    ListNode laterNode{nullptr, nullptr, &later};
    ListNode albumNode{nullptr, nullptr, &albumTrack};
    insertAfter(second->next, &laterNode);
    insertAfter(&laterNode, &albumNode);

    ListNode shuffle{}, pool{};
    shuffle.next = shuffle.prev = &shuffle;
    pool.next = pool.prev = &pool;
    ListNode originalShuffle{nullptr, nullptr, second->next->value};
    ListNode laterShuffle{nullptr, nullptr, &later};
    ListNode albumPool{nullptr, nullptr, &albumTrack};
    insertBefore(&shuffle, &originalShuffle);
    insertBefore(&shuffle, &laterShuffle);
    insertBefore(&pool, &albumPool);

    const std::unordered_set<void*> inserted{&later, &albumTrack};
    ListNode* linearCursor = &albumNode;
    ListNode* shuffleCursor = &laterShuffle;
    ListNode* poolCursor = nullptr;
    std::vector<ListNode*> removed;
    auto record = [&](ListNode* node) { removed.push_back(node); };
    removeInsertedListEntries(&shuffle, shuffleCursor, inserted, record);
    removeInsertedListEntries(&pool, poolCursor, inserted, record);
    removeInsertedListEntries(first, linearCursor, inserted, record);
    removeInsertedListEntries(second, linearCursor, inserted, record);

    assert((queue.order() == std::vector<jlong>{1, 2, 3, 4, 5, 6}));
    assert(removed.size() == 4);
    assert(linearCursor == second->next && trackGuid(linearCursor->value) == 4);
    assert(shuffleCursor == &originalShuffle && originalShuffle.next == &shuffle);
    assert(pool.next == &pool && pool.prev == &pool);
}

} // namespace

int main() {
    testQueueInsertion();
    testQueueSourceRestoration();
    constexpr size_t count = 10000;
    std::vector<jlong> initial(count);
    std::iota(initial.begin(), initial.end(), 1);

    for (size_t groupSize : {count, size_t{1}, size_t{13}}) {
        TestQueue queue(count, groupSize);
        auto desired = initial;
        std::mt19937 rng(42);
        std::shuffle(desired.begin(), desired.end(), rng);
        auto moves = movesFor(desired);
        auto stale = initial;
        std::swap(stale[0], stale[1]);
        assert(!applyLinearQueueMoves(queue.playlist(), stale, moves));
        assert(queue.order() == initial);

        auto invalidMoves = moves;
        invalidMoves[invalidMoves.size() - 3] = count + 1;
        assert(!applyLinearQueueMoves(queue.playlist(), initial, invalidMoves));
        assert(queue.order() == initial);

        const auto start = std::chrono::steady_clock::now();
        assert(applyLinearQueueMoves(queue.playlist(), initial, moves));
        const auto elapsed = std::chrono::duration<double, std::milli>(
            std::chrono::steady_clock::now() - start
        ).count();
        assert(queue.order() == desired);
        std::printf("%zu tracks, group size %zu, %zu moves: %.2f ms\n", count, groupSize, moves.size() / 3, elapsed);
    }
}
