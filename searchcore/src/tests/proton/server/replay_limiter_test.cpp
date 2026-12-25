// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include <vespa/check_require.h>
#include <vespa/searchcore/proton/server/i_replay_limiter_token_receiver.h>
#include <vespa/searchcore/proton/server/replay_limiter.h>
#include <vespa/searchcore/proton/server/replay_limiter_token.h>
#include <vespa/vespalib/gtest/gtest.h>

#include <string>

using proton::IReplayLimiterTokenReceiver;
using proton::ReplayLimiter;
using proton::ReplayLimiterToken;

inline namespace replay_limiter_test {

class MockReplayLimiterTokenReceiver : public IReplayLimiterTokenReceiver,
                                       public std::enable_shared_from_this<MockReplayLimiterTokenReceiver> {

    std::shared_ptr<ReplayLimiter>      _replay_limiter;
    std::shared_ptr<ReplayLimiterToken> _token;

public:
    MockReplayLimiterTokenReceiver(std::shared_ptr<ReplayLimiter> replay_limiter);
    ~MockReplayLimiterTokenReceiver() override;
    void receive_replay_limiter_token(std::shared_ptr<proton::ReplayLimiterToken> token) noexcept override;
    void drop_token() noexcept { _token.reset(); }
    bool has_token() const noexcept { return static_cast<bool>(_token); }
    void async_acquire_token() noexcept { _replay_limiter->async_acquire_token(shared_from_this()); }
};

MockReplayLimiterTokenReceiver::MockReplayLimiterTokenReceiver(std::shared_ptr<ReplayLimiter> replay_limiter)
    : proton::IReplayLimiterTokenReceiver(),
      std::enable_shared_from_this<MockReplayLimiterTokenReceiver>(),
      _replay_limiter(std::move(replay_limiter)),
      _token() {
}

MockReplayLimiterTokenReceiver::~MockReplayLimiterTokenReceiver() = default;

void MockReplayLimiterTokenReceiver::receive_replay_limiter_token(
    std::shared_ptr<proton::ReplayLimiterToken> token) noexcept {
    _token = std::move(token);
}

} // namespace replay_limiter_test

class ReplayLimiterTest : public ::testing::Test {
protected:
    std::shared_ptr<ReplayLimiter> _limiter;
    ReplayLimiterTest();
    ~ReplayLimiterTest() override;
    void make_limiter(uint32_t limit) noexcept { _limiter = std::make_shared<ReplayLimiter>(limit); }
    void drop_limiter() noexcept { _limiter.reset(); }
    std::shared_ptr<MockReplayLimiterTokenReceiver> make_receiver() noexcept {
        return std::make_shared<MockReplayLimiterTokenReceiver>(_limiter);
    }
};

ReplayLimiterTest::ReplayLimiterTest() : ::testing::Test(), _limiter() {
}

ReplayLimiterTest::~ReplayLimiterTest() = default;

TEST_F(ReplayLimiterTest, replay_limit_tokens_created_within_limits) {
    make_limiter(2);
    auto receiver1 = make_receiver();
    auto receiver2 = make_receiver();
    auto receiver3 = make_receiver();
    auto receiver4 = make_receiver();
    auto receiver5 = make_receiver();
    drop_limiter();
    receiver1->async_acquire_token();
    receiver2->async_acquire_token();
    receiver3->async_acquire_token();
    receiver4->async_acquire_token();
    receiver5->async_acquire_token();
    EXPECT_TRUE(receiver1->has_token());
    EXPECT_TRUE(receiver2->has_token());
    EXPECT_FALSE(receiver3->has_token());
    EXPECT_FALSE(receiver4->has_token());
    EXPECT_FALSE(receiver5->has_token());
    receiver4.reset();
    receiver1->drop_token();
    EXPECT_FALSE(receiver1->has_token());
    EXPECT_TRUE(receiver2->has_token());
    EXPECT_TRUE(receiver3->has_token());
    EXPECT_FALSE(receiver5->has_token());
    receiver3->drop_token();
    EXPECT_FALSE(receiver1->has_token());
    EXPECT_TRUE(receiver2->has_token());
    EXPECT_FALSE(receiver3->has_token());
    EXPECT_TRUE(receiver5->has_token());
}
