// SPDX-License-Identifier: MIT
pragma solidity 0.8.28;

/// EIP-7702 수집 컨트랙트(설계 8.4, CHN-11, CHN-12).
/// 입금 주소가 이 컨트랙트에 코드를 위임하면, 릴레이어가 입금 주소를 호출해 토큰 잔액 전부를 수탁 지갑으로 옮긴다.
///
/// - 수탁 지갑과 릴레이어 주소는 배포 시 immutable로 바이트코드에 고정한다. 위임 실행 중에는 저장소가
///   입금 주소의 것이므로 저장소 변수를 쓰지 않는다. 바꾸는 함수도 두지 않는다.
/// - 수집 함수는 릴레이어만 호출할 수 있다.
/// - 수집 함수는 지정한 토큰의 잔액 전부를 수탁 지갑으로만 보낸다. 수신처를 인자로 받지 않는다.
/// - 그 외 임의 호출, 소유자, 이더 수신 기능을 두지 않는다.
contract SweepDelegate {
    address public immutable vault;
    address public immutable relayer;

    error ZeroAddress();
    error NotRelayer();
    error NotContract();
    error TransferFailed();

    constructor(address vault_, address relayer_) {
        if (vault_ == address(0) || relayer_ == address(0)) revert ZeroAddress();
        vault = vault_;
        relayer = relayer_;
    }

    /// 이 주소(위임 실행 중에는 입금 주소)가 가진 token 잔액 전부를 수탁 지갑으로 보내고 보낸 양을 돌려준다.
    function sweep(address token) external returns (uint256 amount) {
        if (msg.sender != relayer) revert NotRelayer();
        if (token.code.length == 0) revert NotContract();
        amount = IERC20Balance(token).balanceOf(address(this));
        if (amount == 0) return 0;
        // 반환값이 없는 토큰과 false를 돌려주는 토큰을 모두 처리한다.
        (bool ok, bytes memory ret) = token.call(abi.encodeWithSelector(IERC20Balance.transfer.selector, vault, amount));
        if (!ok || (ret.length != 0 && !abi.decode(ret, (bool)))) revert TransferFailed();
    }
}

interface IERC20Balance {
    function balanceOf(address account) external view returns (uint256);
    function transfer(address to, uint256 value) external returns (bool);
}
