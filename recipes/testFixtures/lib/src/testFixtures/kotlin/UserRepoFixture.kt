/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import com.example.android.recipes.fixtureLib.R
import com.google.common.truth.Truth.assertThat

/**
 * Test fixture written in Kotlin. It provides a fake [UserRepository] and assertion helpers that
 * consumers of the `lib` test fixtures can use in their tests.
 */
class UserRepoFixture {

    private val users = mutableMapOf(
        1 to User(1, "Bob", "Wilson", "active"),
        2 to User(2, "John", "Johnson", "vacation"),
    )

    fun getRepository(): UserRepository = object : UserRepository {
        private val events = mutableListOf<Int>()

        override fun getUsers(): List<User> = users.values.toList()

        override fun updateUser(user: User) {
            users[user.id] = user
            events.add(R.string.userUpdated)
        }

        override fun getUserEvents(): List<Int> = events.toList()
    }

    fun getUsers(): List<User> = users.values.toList()

    fun inDataSet(user: User) {
        assertThat(users[user.id]).isEqualTo(user)
    }

    fun assertEventIsUpdateUser(event: Int) {
        assertThat(event).isEqualTo(R.string.userUpdated)
    }
}
