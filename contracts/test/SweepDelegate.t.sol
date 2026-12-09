// SPDX-License-Identifier: MIT
pragma solidity 0.8.28;

import {SweepDelegate} from "../src/SweepDelegate.sol";
import {TestToken} from "../src/TestToken.sol";

/// forge-std 없이 쓰는 최소 cheatcode 인터페이스.
interface Vm {
    struct SignedDelegation {
        uint8 v;
        bytes32 r;
        bytes32 s;
        uint64 nonce;
        address implementation;
    }

    function addr(uint256 privateKey) external pure returns (address);
    function randomUint() external returns (uint256);
    function prank(address sender) external;
    function expectRevert(bytes4 selector) external;
    function expectRevert() external;
    function signAndAttachDelegation(address implementation, uint256 privateKey) external returns (SignedDelegation memory);
}

/// 수집 컨트랙트 테스트(TC-CHN-11, CHN-12). 키는 실행마다 무작위로 만든다.
contract SweepDelegateTest {
    Vm constant vm = Vm(address(uint160(uint256(keccak256("hevm cheat code")))));

    address vault = address(0xBEEF);
    address relayer = address(0xCAFE);
    address stranger = address(0xBAD);
    SweepDelegate delegate;
    TestToken token;
    address depositAddress;

    function setUp() public {
        delegate = new SweepDelegate(vault, relayer);
        token = new TestToken();
        uint256 depositKey = (vm.randomUint() % (type(uint128).max - 1)) + 1;
        depositAddress = vm.addr(depositKey);
        vm.signAndAttachDelegation(address(delegate), depositKey);
        token.mint(depositAddress, 1_000_000);
    }

    function test_relayer_sweeps_whole_balance_to_vault() public {
        vm.prank(relayer);
        uint256 amount = SweepDelegate(depositAddress).sweep(address(token));

        _assertEq(amount, 1_000_000);
        _assertEq(token.balanceOf(depositAddress), 0);
        _assertEq(token.balanceOf(vault), 1_000_000);
    }

    function test_TC_CHN_11_non_relayer_call_is_rejected() public {
        vm.prank(stranger);
        vm.expectRevert(SweepDelegate.NotRelayer.selector);
        SweepDelegate(depositAddress).sweep(address(token));

        // 입금 주소 자신도 릴레이어가 아니다.
        vm.prank(depositAddress);
        vm.expectRevert(SweepDelegate.NotRelayer.selector);
        SweepDelegate(depositAddress).sweep(address(token));

        _assertEq(token.balanceOf(depositAddress), 1_000_000);
    }

    function test_TC_CHN_11_recipient_cannot_be_changed() public {
        // 수신처를 바꾸는 함수가 없다. 흔히 쓰는 변경·임의 호출 함수 선택자는 모두 되돌려진다.
        bytes[4] memory attempts = [
            abi.encodeWithSignature("setVault(address)", stranger),
            abi.encodeWithSignature("transferOwnership(address)", stranger),
            abi.encodeWithSignature("execute(address,uint256,bytes)", address(token), 0,
                abi.encodeWithSelector(TestToken.transfer.selector, stranger, 1_000_000)),
            abi.encodeWithSignature("sweep(address,address)", address(token), stranger)
        ];
        for (uint256 i = 0; i < attempts.length; i++) {
            vm.prank(relayer);
            (bool ok,) = depositAddress.call(attempts[i]);
            require(!ok, "unexpected function accepted");
        }

        // 이더도 받지 않는다.
        (bool sent,) = payable(depositAddress).call{value: 0}("");
        require(!sent, "plain call accepted");

        _assertEq(uint256(uint160(SweepDelegate(depositAddress).vault())), uint256(uint160(vault)));
        _assertEq(uint256(uint160(SweepDelegate(depositAddress).relayer())), uint256(uint160(relayer)));

        vm.prank(relayer);
        SweepDelegate(depositAddress).sweep(address(token));
        _assertEq(token.balanceOf(stranger), 0);
        _assertEq(token.balanceOf(vault), 1_000_000);
    }

    function test_zero_balance_sweep_moves_nothing() public {
        vm.prank(relayer);
        SweepDelegate(depositAddress).sweep(address(token));
        vm.prank(relayer);
        _assertEq(SweepDelegate(depositAddress).sweep(address(token)), 0);
        _assertEq(token.balanceOf(vault), 1_000_000);
    }

    function test_non_contract_token_is_rejected() public {
        vm.prank(relayer);
        vm.expectRevert(SweepDelegate.NotContract.selector);
        SweepDelegate(depositAddress).sweep(stranger);
    }

    function test_zero_address_constructor_is_rejected() public {
        vm.expectRevert(SweepDelegate.ZeroAddress.selector);
        new SweepDelegate(address(0), relayer);
        vm.expectRevert(SweepDelegate.ZeroAddress.selector);
        new SweepDelegate(vault, address(0));
    }

    function _assertEq(uint256 a, uint256 b) private pure {
        require(a == b, "not equal");
    }
}
